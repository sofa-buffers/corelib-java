/*
 * SofaBuffers Java - streaming output encoder (port of ostream.c).
 *
 * SPDX-License-Identifier: MIT
 */
package org.sofabuffers.sofab;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static org.sofabuffers.sofab.WireFormat.T_FIXLEN;
import static org.sofabuffers.sofab.WireFormat.T_FIXLENARRAY;
import static org.sofabuffers.sofab.WireFormat.T_SEQUENCE_END;
import static org.sofabuffers.sofab.WireFormat.T_SEQUENCE_START;
import static org.sofabuffers.sofab.WireFormat.T_VARINTARRAY_SIGNED;
import static org.sofabuffers.sofab.WireFormat.T_VARINTARRAY_UNSIGNED;
import static org.sofabuffers.sofab.WireFormat.T_VARINT_SIGNED;
import static org.sofabuffers.sofab.WireFormat.T_VARINT_UNSIGNED;
import static org.sofabuffers.sofab.WireFormat.zigzagEncode;

/**
 * Streaming SofaBuffers encoder writing into a caller-provided byte buffer.
 *
 * <p>The encoder never allocates the output buffer itself: it writes into the
 * array you hand it. When that array fills, the accumulated bytes are passed to
 * an optional {@link FlushSink} and writing resumes at the start of the buffer,
 * so a message larger than the buffer (or larger than RAM) can be streamed out.
 * With no sink, a full buffer raises {@link SofabError#BUFFER_FULL}.
 *
 * <p>An initial {@code offset} reserves space at the front of the buffer for a
 * lower-layer protocol header, avoiding a copy.
 *
 * <p>A buffer installed <b>with</b> a sink must leave at least
 * {@link Sofab#MIN_OUTPUT_BUFFER} usable bytes and is rejected where it is handed
 * over if it does not; a buffer installed without one is subject to no minimum
 * (CORELIB_PLAN §5.1).
 *
 * <p>Writes take a fast path that advances a cursor over the buffer with no
 * per-byte bounds check whenever the remaining room is known to be sufficient
 * (a varint is at most ten bytes; a float four or eight); a buffer-spanning slow
 * path that flushes mid-value is used only when the buffer is too small to hold
 * the value outright. Raw string / blob payloads are copied in bulk up to each
 * buffer boundary. The wire output is identical regardless of buffer size.
 *
 * <p>A field is written with as few stores as its shape allows: a multi-byte
 * varint is assembled in a register and written with one eight-byte store, a
 * one-byte header and one-byte value go out together as one two-byte store, and a
 * whole {@code fp32} field — header, {@code fixlen_word} and payload — fits one
 * eight-byte store. A store may therefore reach past the field it wrote, leaving
 * up to seven <b>scratch bytes</b> in the buffer immediately after the current
 * write position. They are never part of the message and never escape: they sit
 * strictly between {@link #bytesUsed()} and the end of the buffer, are overwritten
 * by the next write, and only {@code [0, bytesUsed())} is ever handed to a
 * {@link FlushSink}. Bytes before the starting {@code offset} — the region
 * reserved for a lower-layer header — are
 * never touched. A buffer with fewer than ten bytes free falls back to the
 * byte-at-a-time path, so small buffers see no scratch writes at all.
 *
 * <p>Sequences are framed <b>lazily</b>: {@link #writeSequenceBeginLazy(int)}
 * holds the header back until the sequence turns out to have content. A
 * sequence-typed <b>field</b> that receives none is therefore dropped entirely
 * rather than emitted as an empty frame (MESSAGE_SPEC §2) — "always framed" is no
 * longer true for a field. It is still true for a wrapper-array <b>element</b>,
 * whose presence carries the array's length (§5.1); that position closes with
 * {@link #writeSequenceEndKeep()}, which forces the frame out. Held-back ids are
 * encoder state, not buffer content, so this never interacts with flushing, and
 * the run grows to the full {@link Sofab#MAX_DEPTH} so the output is canonical at
 * every legal depth.
 *
 * <p>This class is not thread-safe; encode one message from one thread.
 *
 * <h2>Example</h2>
 * <pre>{@code
 * byte[] buf = new byte[64];
 * OStream os = new OStream(buf);
 * os.writeUnsigned(1, 42);
 * os.writeSigned(2, -7);
 * os.writeString(3, "hi");
 * int used = os.bytesUsed();
 * }</pre>
 */
public final class OStream {

    /**
     * Slots in the held-back-header run's overflow array — every nesting level
     * except the outermost, which {@link #pending0} holds as a scalar. It is a
     * fixed size, not a starting one: the run reaches the full
     * {@link Sofab#MAX_DEPTH}, which is what makes this encoder canonical at every
     * legal nesting depth (CORELIB_PLAN §6.0.1, "How deep the hold-back reaches" —
     * only a constrained profile may bound the run and frame eagerly beyond it),
     * and CORELIB_PLAN §6.6 requires that bounded state to be sized at
     * construction rather than grown on a {@code write} path.
     */
    private static final int PENDING_SLOTS = Sofab.MAX_DEPTH - 1;

    /**
     * Little-endian views over a {@code byte[]}. A float payload — and the
     * eight-byte window a varint is assembled in — is written with one
     * intrinsified unaligned store instead of a byte at a time, paying a single
     * bounds check rather than one per byte.
     */
    private static final VarHandle LE_INT =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LE_LONG =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LE_SHORT =
            MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);

    /** One per byte lane: the continuation bit of each of eight varint bytes. */
    private static final long CONT_BITS = 0x8080_8080_8080_8080L;

    /**
     * Bytes of room that let {@link #putVarint} assemble a varint in a single
     * eight-byte store: ten covers the longest varint, and the store itself
     * always touches eight bytes from the write position.
     */
    private static final int VARINT_ROOM = 10;

    /**
     * Room needed to write a field header and a scalar value with one cursor and
     * one bounds test: a header is at most five bytes ({@code id << 3} spans 34
     * bits) and a value at most ten.
     */
    private static final int FIELD_ROOM = 15;

    private byte[] buffer;
    private int end;
    private int offset;
    private final FlushSink sink;

    /**
     * Set by {@link #bufferSet}, read and cleared by the flush the call happened
     * inside. CORELIB_PLAN §5.1: a sink that <b>takes</b> the buffer it was handed
     * installs a replacement before returning, and writing then resumes at
     * <em>that installation's</em> offset; a sink that returns without installing
     * anything copied, and writing resumes at offset 0 in the still-active buffer.
     * The encoder cannot tell the two apart by any other means, so this flag is
     * what keeps a flush from overwriting the cursor an installation just set.
     *
     * <p>The offset belongs to the installation and is consumed by the flush it
     * belongs to, so the flag is cleared at every handover: a {@code bufferSet}
     * made outside a sink arms nothing for a later flush.
     */
    private boolean installed;

    /** Number of nested sequences currently open; bounded by {@link Sofab#MAX_DEPTH}. */
    private int depth;

    /**
     * Ids of the innermost open sequences whose header has not been written yet
     * (MESSAGE_SPEC §2 lazy framing). Always a contiguous suffix of the open
     * sequences — every entry is held back, and nothing below it is — so
     * {@link #writeSequenceEnd()} can simply pop the last entry. Writing any
     * field commits the whole run at once, and there is no other way to leave it;
     * the invariant therefore holds by construction.
     *
     * <p><b>Sized at construction</b> to {@link #PENDING_SLOTS}, never afterwards.
     * CORELIB_PLAN §6.0.1 names this run as fixed-size state — "at most
     * {@code MAX_DEPTH} ids, sized at construction" — and §6.6 forbids growing it
     * on a {@code write} path even though {@code MAX_DEPTH}, not the wire, is what
     * bounds it. The hold-back therefore reaches the full {@link Sofab#MAX_DEPTH}
     * with no allocation after setup.
     */
    private final int[] pending = new int[PENDING_SLOTS];

    /**
     * The outermost held-back id, kept out of {@link #pending} so that a stream
     * whose sequences never nest — much the commonest shape — reads and writes a
     * scalar rather than touching the array at all. {@link #pending} carries
     * entries two and beyond.
     */
    private int pending0;

    /** Total number of held-back ids: {@link #pending0} plus {@link #pending}. */
    private int nPending;

    /**
     * The per-thread scratch buffer {@link #overScratch} hands out. Never null once
     * a thread has asked for one, and only ever replaced by a longer array.
     */
    private static final ThreadLocal<byte[]> SCRATCH = new ThreadLocal<>();

    /**
     * The per-thread encoder {@link #overScratch} hands out, re-armed onto
     * {@link #SCRATCH} at every call. An encoder is a fixed-size object — the
     * {@code MAX_DEPTH}-wide {@link #pending} run included (§6.6) — so building one
     * per one-shot {@code encode()} would allocate a kilobyte per message for state
     * the previous message has finished with. Reuse and the scratch buffer have the
     * same lifetime rule and the same hazard, stated once in {@link #overScratch}.
     */
    private static final ThreadLocal<OStream> SCRATCH_STREAM = new ThreadLocal<>();

    /**
     * Create an encoder over {@code buffer} with no flush sink. Writing past the
     * end of the buffer raises {@link SofabError#BUFFER_FULL}.
     *
     * @param buffer caller-owned output buffer
     */
    public OStream(byte[] buffer) {
        this(buffer, 0, null);
    }

    /**
     * Like {@link #OStream(byte[])} but begin writing at {@code offset} bytes
     * into the buffer, reserving room for a lower-layer header.
     *
     * @param buffer caller-owned output buffer
     * @param offset initial write position ({@code 0..buffer.length})
     */
    public OStream(byte[] buffer, int offset) {
        this(buffer, offset, null);
    }

    /**
     * Create an encoder with a flush {@code sink}. When the buffer fills, the
     * accumulated bytes are passed to {@code sink} and writing resumes at the
     * start of the buffer.
     *
     * <p>With a sink the buffer must leave at least {@link Sofab#MIN_OUTPUT_BUFFER}
     * usable bytes — {@code buffer.length - offset} — and is rejected here if it
     * does not (CORELIB_PLAN §5.1).
     *
     * @param buffer caller-owned output buffer
     * @param offset initial write position ({@code 0..buffer.length})
     * @param sink   flush sink, or {@code null} for none
     * @throws IllegalArgumentException if the buffer is {@code null}, the offset is
     *                                  out of range, or a sink is given and the
     *                                  buffer leaves less than
     *                                  {@link Sofab#MIN_OUTPUT_BUFFER} usable bytes
     */
    public OStream(byte[] buffer, int offset, FlushSink sink) {
        // The one moment an encoder allocates (CORELIB_PLAN §6.6): this object and
        // its fixed-size `pending` run. write/flush allocate nothing.
        checkHandover(buffer, offset, sink);
        this.buffer = buffer;
        this.end = buffer.length;
        this.offset = offset;
        this.sink = sink;
    }

    /**
     * Validate a buffer where it is handed over — at construction and at every
     * mid-stream {@link #bufferSet} — so a buffer that cannot be written into is
     * refused there rather than partway through a message (CORELIB_PLAN §5.1).
     *
     * <p>{@link Sofab#MIN_OUTPUT_BUFFER} applies only when a {@code sink} is
     * present. Without one no flush can occur, so §5.1 imposes no minimum: the
     * buffer either holds the message or reports {@link SofabError#BUFFER_FULL},
     * and a caller sizing from the generated {@code MAX_SIZE} keeps an exact fit.
     *
     * <p>"No minimum" includes <b>zero</b>, which is where the exact fit ends up:
     * MESSAGE_SPEC §2 makes the all-default message the empty byte string, so a
     * message with no fields has {@code MAX_SIZE == 0} and a caller sizing from it
     * hands over an empty array. That is an installation with no room left rather
     * than a broken one — writing into it is {@link SofabError#BUFFER_FULL} — and
     * only the sink case below still rejects it, because a sink it could never
     * flush through is the configuration §5.1 forbids.
     */
    private static void checkHandover(byte[] buffer, int offset, FlushSink sink) {
        if (buffer == null) {
            throw new IllegalArgumentException("buffer must not be null");
        }
        if (offset < 0 || offset > buffer.length) {
            throw new IllegalArgumentException("offset out of range");
        }
        if (sink != null && buffer.length - offset < Sofab.MIN_OUTPUT_BUFFER) {
            throw new IllegalArgumentException(
                    "streaming buffer leaves " + (buffer.length - offset)
                            + " usable bytes, minimum is " + Sofab.MIN_OUTPUT_BUFFER);
        }
    }

    /**
     * Number of bytes written to the active buffer since the last flush.
     *
     * @return the byte count
     */
    public int bytesUsed() {
        return offset;
    }

    /**
     * An encoder over a <b>per-thread scratch buffer</b> of at least {@code size}
     * bytes — the mechanism behind a one-shot {@code encode()} that returns a fresh
     * array without re-allocating (and re-zeroing) a worst-case buffer per call.
     *
     * <p>{@code size} is the caller's: CORELIB_PLAN §5.1 leaves the output buffer's
     * size to the layer that knows the message, so generated code passes its own
     * {@code MAX_SIZE} and this library never invents one. What lives here is only
     * the reuse — a thread-confined array, kept between calls and grown, never
     * shrunk, to the largest size that thread has asked for. Encoding several
     * message types on one thread therefore shares one buffer, and the returned
     * stream may be over a <em>longer</em> array than requested; bound the message
     * by its own {@code MAX_SIZE} rather than by the buffer's length.
     *
     * <p>The buffer <b>and the encoder over it</b> are <b>reused, not owned</b>:
     * everything written into the buffer is valid only until the same thread calls
     * this again, and this method hands that thread the same {@code OStream} object
     * every time, re-armed at offset 0. Take the bytes out with
     * {@link #copyOfBytesUsed()} before the next call, and do not call it
     * re-entrantly — an {@code encode()} reached from inside another message's
     * {@code serialize} on the same thread overwrites the outer one's bytes, and now
     * its cursor with them. A caller that needs to hold either hands in its own
     * buffer with {@link #OStream(byte[])} instead.
     *
     * <p>The stream has no {@link FlushSink}: a scratch buffer sized to hold the
     * whole message has nowhere to flush to, and a message that outgrows it raises
     * {@link SofabError#BUFFER_FULL} — the streaming path is the caller's own
     * buffer plus a sink.
     *
     * @param size smallest buffer that will do, normally the generated
     *             {@code MAX_SIZE} — {@code 0} for a message with no fields, whose
     *             encoding is the empty byte string
     * @return an encoder positioned at the start of this thread's scratch buffer
     * @throws IllegalArgumentException if {@code size} is negative
     */
    public static OStream overScratch(int size) {
        if (size < 0) {
            throw new IllegalArgumentException("scratch buffer size must not be negative");
        }
        byte[] buf = SCRATCH.get();
        if (buf == null || buf.length < size) {
            buf = new byte[size];
            SCRATCH.set(buf);
        }
        OStream os = SCRATCH_STREAM.get();
        if (os == null) {
            os = new OStream(buf);
            SCRATCH_STREAM.set(os);
        } else {
            // Re-arm onto the tracked scratch buffer rather than whatever buffer the
            // previous holder may have installed, and clear the depth and hold-back
            // state an abandoned encode can leave behind.
            os.reset(buf);
        }
        return os;
    }

    /**
     * An exact-size copy of {@code [0, bytesUsed())} — the bytes standing in the
     * active buffer.
     *
     * <p>This is how a one-shot encode ends: write the whole message into a buffer
     * that holds it, then hand the caller an array of exactly the message's length.
     * It pairs with {@link #overScratch}, whose buffer must not escape, and it is
     * the only way to get bytes out of one. It says nothing about a stream with a
     * {@link FlushSink}, where earlier bytes have already left the buffer.
     *
     * @return the bytes written so far, copied out
     */
    public byte[] copyOfBytesUsed() {
        return Arrays.copyOf(buffer, offset);
    }

    /**
     * Flush any pending bytes to the sink (if one is set) and report how many
     * bytes were pending. With no sink the buffer is left intact.
     *
     * <p>This is a buffer handover like the automatic one: a sink that takes the
     * buffer may install a replacement with {@link #bufferSet}, and writing then
     * resumes at that installation's offset rather than at 0.
     *
     * @return number of bytes that were pending
     * @throws IOException if the sink fails
     */
    public int flush() throws IOException {
        int used = offset;
        if (used > 0 && sink != null) {
            handOver(used);
        }
        return used;
    }

    /**
     * Replace the active buffer (typically from within a flush sink), resuming
     * writes at {@code offset} in the new buffer.
     *
     * <p>Called from within a {@link FlushSink} this is how a sink that <b>takes</b>
     * the buffer it was handed hands the encoder a replacement (CORELIB_PLAN §5.1);
     * a sink that returns without calling it copied, and writing resumes at 0 in
     * the buffer that is still active. The start offset belongs to the
     * installation, not to the buffer: passing the <b>same</b> array again is a new
     * installation like any other, which is how a sink re-arms header room in every
     * flushed unit. The offset is consumed by the flush it was installed in, so the
     * next flush the sink returns from bare resumes at 0 again.
     *
     * <p>On a stream that carries a sink the replacement must leave at least
     * {@link Sofab#MIN_OUTPUT_BUFFER} usable bytes — {@code buffer.length - offset}
     * — and is rejected here if it does not, which is why a sink cannot hand back
     * storage the encoder could not write a single byte into (CORELIB_PLAN §5.1).
     * On a sink-less stream no minimum applies.
     *
     * @param buffer new caller-owned output buffer
     * @param offset initial write position ({@code 0..buffer.length})
     * @throws IllegalArgumentException if the buffer is {@code null}, the offset is
     *                                  out of range, or this stream carries a sink
     *                                  and the buffer leaves less than
     *                                  {@link Sofab#MIN_OUTPUT_BUFFER} usable bytes
     */
    public void bufferSet(byte[] buffer, int offset) {
        checkHandover(buffer, offset, this.sink);
        this.buffer = buffer;
        this.end = buffer.length;
        this.offset = offset;
        this.installed = true;
    }

    /**
     * Return this stream to its just-constructed state, writing into {@code buffer}
     * from its start, so a caller encoding many messages in a row (a server loop,
     * the generated {@code encode} helper) can hold one instance instead of letting
     * each encode allocate and immediately discard one.
     *
     * <p>The {@link FlushSink} is <b>not</b> part of what is reset: it is fixed at
     * construction, so this resets a sink-carrying stream to a sink-carrying one and
     * a sink-less stream to a sink-less one. Reuse therefore stays within one
     * output discipline — an instance built for streaming cannot be recycled into a
     * one-shot encode, or the other way round.
     *
     * <p>Unlike {@link #bufferSet} this also clears the sequence nesting depth and
     * the held-back sequence run. That is the whole point for reuse: an encode that
     * threw part-way leaves the depth counter non-zero and can leave sequence
     * headers pending, and carrying either into the next message on the same thread
     * would corrupt its nesting validation or prepend a stale {@code sequence start}
     * to it — three bytes instead of two for one open sequence, and 498 instead of
     * four at {@link Sofab#MAX_DEPTH}.
     *
     * <p>The {@link #pending} array keeps its allocation — it is sized once at
     * construction and never re-made — and it is never read while
     * {@link #nPending} is zero, which is cleared here. Everything else this class declares is restored, and
     * {@code ResetCoversEveryFieldTest} holds that to every field added later.
     *
     * @param buffer caller-owned output buffer
     */
    public void reset(byte[] buffer) {
        bufferSet(buffer, 0);
        this.depth = 0;
        this.nPending = 0;
        this.pending0 = 0;
        // bufferSet marks an installation; a reset is not one made from inside a
        // flush, so it arms nothing for the next handover.
        this.installed = false;
    }

    // --- primitives ---------------------------------------------------------

    /** Hand the full buffer to the sink and resume writing, or fail if there is none. */
    private void flushFull() throws IOException {
        if (sink == null) {
            throw new SofabException(SofabError.BUFFER_FULL);
        }
        handOver(offset);
        if (offset >= end) {
            // The sink installed a buffer with no room left, and a write is in
            // flight: report it here rather than let the caller loop forever
            // copying zero bytes at a time.
            throw new SofabException(SofabError.BUFFER_FULL);
        }
    }

    /**
     * Hand {@code used} buffered bytes to the sink and settle where writing goes
     * next (CORELIB_PLAN §5.1): the offset of the replacement the sink installed if
     * it took the buffer, or 0 in the still-active buffer if it copied. The flag is
     * cleared first, so only an installation made from inside <em>this</em> call
     * counts, and it is consumed here.
     */
    private void handOver(int used) throws IOException {
        installed = false;
        sink.flush(buffer, 0, used);
        if (installed) {
            installed = false;
        } else {
            offset = 0;
        }
    }

    /** Append one byte, flushing the full buffer first if it has no room. */
    private void pushByte(int b) throws IOException {
        if (offset >= end) {
            flushFull();
        }
        buffer[offset++] = (byte) b;
    }

    private void pushRaw(byte[] data, int from, int len) throws IOException {
        // Copy in bulk up to each buffer boundary instead of byte-by-byte, so a
        // large payload streams out in a handful of System.arraycopy calls.
        int src = from;
        int remaining = len;
        while (remaining > 0) {
            if (offset >= end) {
                flushFull();
            }
            int n = Math.min(end - offset, remaining);
            System.arraycopy(data, src, buffer, offset, n);
            offset += n;
            src += n;
            remaining -= n;
        }
    }

    private void writeVarint(long value) throws IOException {
        // Fast path: a base-128 varint is at most 10 bytes. When that much room is
        // guaranteed, write it with no per-byte bounds or flush check (the protobuf
        // "write into a contiguous buffer" technique). Single-byte values (field
        // headers, small scalars) are by far the most common and cost one store.
        int p = offset;
        if (end - p >= VARINT_ROOM) {
            offset = putVarint(buffer, p, value);
            return;
        }
        writeVarintSlow(value);
    }

    /** Buffer-spanning varint write: flushes mid-value when the buffer is tiny. */
    private void writeVarintSlow(long value) throws IOException {
        do {
            int b = (int) (value & 0x7F);
            value >>>= 7;
            if (value != 0) {
                b |= 0x80;
            }
            pushByte(b);
        } while (value != 0);
    }

    /** Write four little-endian bytes, fast when the buffer has room. */
    private void putLe32(int bits) throws IOException {
        int p = offset;
        if (end - p >= 4) {
            LE_INT.set(buffer, p, bits);
            offset = p + 4;
            return;
        }
        pushByte(bits & 0xFF);
        pushByte((bits >>> 8) & 0xFF);
        pushByte((bits >>> 16) & 0xFF);
        pushByte((bits >>> 24) & 0xFF);
    }

    /** Write eight little-endian bytes, fast when the buffer has room. */
    private void putLe64(long bits) throws IOException {
        int p = offset;
        if (end - p >= 8) {
            LE_LONG.set(buffer, p, bits);
            offset = p + 8;
            return;
        }
        for (int i = 0; i < 8; i++) {
            pushByte((int) ((bits >>> (i * 8)) & 0xFF));
        }
    }

    /**
     * Validate {@code id} and write the field header varint
     * {@code (id << 3) | wireType}.
     *
     * <p>This is the single choke point every field write in this class passes
     * through — the scalar, fixlen, float, string, blob and both array writers all
     * compose their header here — so it is also where a held-back sequence run is
     * committed: the field about to be written is content, which means every
     * enclosing sequence is non-default and must be framed after all
     * (MESSAGE_SPEC §2).
     */
    private void writeIdType(int id, int wireType) throws IOException {
        beginField(id);
        writeVarint(((long) id << 3) | wireType);
    }

    /**
     * Validate {@code id} and settle any held-back sequence run, the two things
     * every field write does before its first byte reaches the buffer. Split out of
     * {@link #writeIdType} so a writer that emits its header and value together can
     * share them without also being forced through a separate header write.
     */
    private void beginField(int id) throws IOException {
        // The id ceiling is ID_MAX == INT32_MAX (§6.2), so an int argument can only
        // leave the range downwards: the sign test is the whole check, and this is
        // the encoder's per-field choke point.
        if (id < 0) {
            throw new SofabException(SofabError.ARGUMENT, "id " + id);
        }
        // No wire-type exemption is needed here. A sequence *header* never passes
        // through this method — writeSequenceBeginLazy holds it back and
        // commitPending emits it directly — and both closers settle the run
        // themselves before they get here (end() returns early when its own header
        // is still pending; endKeep() commits first), so the end marker only ever
        // arrives with an empty run. Committing unconditionally is therefore both
        // exact and the safe behaviour for any future caller.
        if (nPending != 0) {
            commitPending();
        }
    }

    /**
     * Write a field header and a scalar varint value together. Both are at most
     * fifteen bytes, so one room test and one cursor cover the pair, halving the
     * bounds/flush checks and the {@code offset} round trips a field costs.
     */
    private void writeIdTypeValue(int id, int wireType, long value) throws IOException {
        beginField(id);
        int p = offset;
        if (end - p >= FIELD_ROOM) {
            byte[] b = buffer;
            long header = ((long) id << 3) | wireType;
            if (((header | value) & ~0x7FL) == 0) {
                // Both halves are one byte — an id below 16 with a small value,
                // which is most of a typical message — so the whole field is one
                // two-byte store instead of two bounds-checked single-byte ones.
                LE_SHORT.set(b, p, (short) (header | (value << 8)));
                offset = p + 2;
                return;
            }
            offset = putVarint(b, putVarint(b, p, header), value);
            return;
        }
        writeVarint(((long) id << 3) | wireType);
        writeVarint(value);
    }

    /**
     * Write out the held-back sequence headers, outermost first. Runs at most once
     * per non-default sequence run, never per field.
     */
    private void commitPending() throws IOException {
        int n = nPending;
        nPending = 0;
        writeVarint(((long) pending0 << 3) | T_SEQUENCE_START);
        for (int i = 0; i < n - 1; i++) {
            writeVarint(((long) pending[i] << 3) | T_SEQUENCE_START);
        }
    }

    // --- scalar writers -----------------------------------------------------

    /**
     * Write an unsigned-integer field. The {@code long} is treated as an
     * unsigned 64-bit value.
     *
     * @param id    field id ({@code 0..ID_MAX})
     * @param value unsigned value
     * @throws IOException on buffer overflow (no sink) or sink failure
     */
    public void writeUnsigned(int id, long value) throws IOException {
        writeIdTypeValue(id, T_VARINT_UNSIGNED, value);
    }

    /**
     * Write a signed-integer field (ZigZag + varint).
     *
     * @param id    field id
     * @param value signed value
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeSigned(int id, long value) throws IOException {
        writeIdTypeValue(id, T_VARINT_SIGNED, zigzagEncode(value));
    }

    /**
     * Write a boolean as an unsigned {@code 0} / {@code 1}.
     *
     * @param id    field id
     * @param value boolean value
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeBoolean(int id, boolean value) throws IOException {
        writeUnsigned(id, value ? 1 : 0);
    }

    // --- fixed-length writers ----------------------------------------------

    /**
     * Write a fixed-length field: the id header, a {@code (len << 3) | subtype}
     * length header, then {@code length} raw bytes from {@code data} (already in
     * wire / little-endian order for floats).
     *
     * <p>A float payload is written with {@link #writeFp32} or {@link #writeFp64},
     * so a {@code NaN} handed in as bytes comes out as the canonical one too.
     *
     * <p>This is the <b>byte-container</b> string entry point, so it carries the
     * same strict-UTF-8 encode obligation as {@link #writeString} (CORELIB_PLAN
     * §6.4, MESSAGE_SPEC §8): with {@link FixlenType#STRING} the payload range is
     * validated and a malformed one is refused with {@link SofabError#ARGUMENT}
     * <em>before</em> any byte is emitted, so this API cannot produce a message
     * that the family's own decoders reject. {@link FixlenType#BLOB}, the type for
     * opaque bytes, passes through unvalidated.
     *
     * @param id      field id
     * @param data    payload bytes (may be {@code null} only if {@code length} is 0)
     * @param from    start offset within {@code data}
     * @param length  number of payload bytes
     * @param subtype fixed-length sub-type
     * @throws SofabException with {@link SofabError#ARGUMENT} if {@code length} is
     *         negative, or if {@code subtype} is {@link FixlenType#STRING} and the
     *         payload range is not well-formed UTF-8
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeFixlen(int id, byte[] data, int from, int length, FixlenType subtype) throws IOException {
        if (length < 0) {
            throw new SofabException(SofabError.ARGUMENT, "length " + length);
        }
        if (subtype == FixlenType.STRING && !Utf8.valid(data, from, from + length)) {
            throw new SofabException(SofabError.ARGUMENT, "invalid UTF-8 string payload");
        }
        // A float payload goes through the float writers, which are where a NaN
        // becomes the canonical one (§4.6).
        if (subtype == FixlenType.FP32 && length == 4) {
            writeFp32(id, Float.intBitsToFloat((int) LE_INT.get(data, from)));
            return;
        }
        if (subtype == FixlenType.FP64 && length == 8) {
            writeFp64(id, Double.longBitsToDouble((long) LE_LONG.get(data, from)));
            return;
        }
        writeRawFixlen(id, data, from, length, subtype);
    }

    /**
     * Write a fixed-length field whose payload needs no look: a blob, or a payload
     * {@link #writeFixlen} has already checked.
     */
    private void writeRawFixlen(int id, byte[] data, int from, int length, FixlenType subtype)
            throws IOException {
        writeIdTypeValue(id, T_FIXLEN, ((long) length << 3) | subtype.raw());
        pushRaw(data, from, length);
    }

    /**
     * Write a 32-bit float field.
     *
     * <p>Every {@code NaN} is written as the one canonical {@code NaN}
     * {@code 0x7FC00000} (CORELIB_PLAN §4.6), which is what
     * {@link Float#floatToIntBits} returns for it. Every other value keeps its
     * exact bits.
     *
     * @param id    field id
     * @param value value
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeFp32(int id, float value) throws IOException {
        int bits = Float.floatToIntBits(value);
        beginField(id);
        int p = offset;
        // Header (<=5) + the constant one-byte fixlen_word + four payload bytes.
        if (end - p >= FIELD_ROOM) {
            byte[] b = buffer;
            long header = ((long) id << 3) | T_FIXLEN;
            if ((header & ~0x7FL) == 0) {
                // Six bytes — a one-byte header, the constant fixlen_word and the
                // payload — fit one eight-byte store, so the commonest float field
                // costs a single bounds-checked write. FIELD_ROOM covers the two
                // scratch bytes past it.
                LE_LONG.set(b, p, header
                        | ((long) ((4 << 3) | FixlenType.FP32.raw()) << 8)
                        | ((bits & 0xFFFF_FFFFL) << 16));
                offset = p + 6;
                return;
            }
            p = putVarint(b, p, header);
            b[p] = (byte) ((4 << 3) | FixlenType.FP32.raw());
            LE_INT.set(b, p + 1, bits);
            offset = p + 5;
            return;
        }
        writeVarint(((long) id << 3) | T_FIXLEN);
        writeVarint((4L << 3) | FixlenType.FP32.raw());
        putLe32(bits);
    }

    /**
     * Write a 64-bit float field. Every {@code NaN} is written as
     * {@code 0x7FF8000000000000}; see {@link #writeFp32}.
     *
     * @param id    field id
     * @param value value
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeFp64(int id, double value) throws IOException {
        long bits = Double.doubleToLongBits(value);
        beginField(id);
        int p = offset;
        // Header (<=5) + the constant one-byte fixlen_word + eight payload bytes.
        if (end - p >= FIELD_ROOM) {
            byte[] b = buffer;
            long header = ((long) id << 3) | T_FIXLEN;
            if ((header & ~0x7FL) == 0) {
                // A one-byte header and the constant fixlen_word go out together,
                // then the payload: two stores for the commonest fp64 field.
                LE_SHORT.set(b, p,
                        (short) (header | (((8 << 3) | FixlenType.FP64.raw()) << 8)));
                LE_LONG.set(b, p + 2, bits);
                offset = p + 10;
                return;
            }
            p = putVarint(b, p, header);
            b[p] = (byte) ((8 << 3) | FixlenType.FP64.raw());
            LE_LONG.set(b, p + 1, bits);
            offset = p + 9;
            return;
        }
        writeVarint(((long) id << 3) | T_FIXLEN);
        writeVarint((8L << 3) | FixlenType.FP64.raw());
        putLe64(bits);
    }

    /**
     * Write a string field (raw UTF-8 bytes, no NUL on the wire).
     *
     * <p>Encoding is <b>always strict</b> UTF-8 (MESSAGE_SPEC §8): a {@code String}
     * is a Unicode string type, so the only value it can hold that is not
     * representable as well-formed UTF-8 is an unpaired UTF-16 surrogate. Such a
     * string is rejected with {@link SofabError#ARGUMENT} <em>before</em> any bytes
     * are written, rather than being silently lossily replaced. There is no strict
     * mode to toggle — for a Unicode string type the check is unconditional.
     *
     * @param id   field id
     * @param text string value
     * @throws SofabException with {@link SofabError#ARGUMENT} if {@code text}
     *         contains an unpaired surrogate (invalid UTF-8)
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeString(int id, String text) throws IOException {
        int len = text.length();
        int ascii = asciiPrefix(text);
        if (ascii == len) {
            writeAsciiString(id, text, len);
            return;
        }
        writeMeasuredString(id, text, utf8Length(text, ascii));
    }

    /**
     * Write a string field whose UTF-8 byte length must not exceed {@code maxlen}.
     *
     * <p>The bound is the caller's -- generated code passes the schema's
     * {@code maxlen} for the field (or the element of a string array); this
     * library holds no bound of its own. A string longer than {@code maxlen}
     * UTF-8 bytes is refused with {@link SofabError#ARGUMENT} <em>before</em> any
     * byte of the field is written, exactly like an unpaired surrogate. The byte
     * length is only known after the measuring pass this method runs anyway, so
     * the comparison costs no second pass and no allocation; a string with more
     * UTF-16 chars than {@code maxlen} is refused before that pass, since every
     * char contributes at least one byte.
     *
     * @param id     field id
     * @param text   string value
     * @param maxlen the most UTF-8 bytes {@code text} may encode to
     * @throws SofabException with {@link SofabError#ARGUMENT} if {@code text}
     *         encodes to more than {@code maxlen} bytes or contains an unpaired
     *         surrogate (invalid UTF-8)
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeString(int id, String text, int maxlen) throws IOException {
        // Same shape as the unbounded write, with the bound compared where each
        // length becomes known: the char count first (a lower bound of the byte
        // length), the byte length after the measuring pass.
        int len = text.length();
        if (len > maxlen) {
            throw overMaxlen(len, maxlen);
        }
        int ascii = asciiPrefix(text);
        if (ascii == len) {
            writeAsciiString(id, text, len);
            return;
        }
        int n = utf8Length(text, ascii);
        if (n > maxlen) {
            throw overMaxlen(n, maxlen);
        }
        writeMeasuredString(id, text, n);
    }

    /**
     * Header and payload of an all-ASCII string of {@code len} chars (= bytes).
     */
    private void writeAsciiString(int id, String text, int len) throws IOException {
        // Encode UTF-8 straight into the output buffer instead of allocating an
        // intermediate byte[] per call (String.getBytes). One pass measures the
        // byte length for the fixlen header, the second emits the bytes.
        //
        // An ALL-ASCII string gets the second pass nearly for free. The measuring
        // pass has to look for the first non-ASCII char anyway; when there is none,
        // the byte length IS the char count and every byte is that char, so the
        // payload is a BULK COPY of the string's own storage instead of a
        // char-at-a-time loop. String.getBytes(int,int,byte[],int) writes exactly
        // those low bytes, and for a Latin-1-coded String -- which an all-ASCII one
        // always is -- that is a System.arraycopy. Identifiers, codes, field names,
        // most of what a schema carries, take this path.
        //
        // getBytes(int,int,byte[],int) is deprecated for the reason that makes it
        // right here: it copies low bytes, not an encoding, so it is wrong for any
        // string that is not known to be single-byte. This one is -- the caller's scan
        // (asciiPrefix) proved every char below 0x80 -- and it is the only way to reach the
        // string's storage without allocating a byte[] first (which is exactly what
        // encoding into the output buffer exists to avoid). Deprecated since 1.1,
        // never marked forRemoval.
        //
        // Length-gated because the copy is a call with its own bounds checks: below
        // ASCII_BULK_MIN the char loop is already fewer instructions than setting
        // one up. Room-gated because the bulk copy cannot flush mid-string, and the
        // room is read AFTER the header: writing it runs beginField, which may
        // commit held-back sequence headers and flush, so the offset before it is
        // not the offset the payload starts at. A string that does not fit falls
        // through to writeUtf8, which is what this path replaces and handles both
        // the in-room loop and the buffer-spanning one.
        writeIdTypeValue(id, T_FIXLEN, ((long) len << 3) | FixlenType.STRING.raw());
        if (len >= ASCII_BULK_MIN && end - offset >= len) {
            text.getBytes(0, len, buffer, offset);
            offset += len;
        } else {
            writeUtf8(text, len);
        }
    }

    /** Header and payload of a string whose UTF-8 length {@code n} is measured. */
    private void writeMeasuredString(int id, String text, int n) throws IOException {
        writeIdTypeValue(id, T_FIXLEN, ((long) n << 3) | FixlenType.STRING.raw());
        writeUtf8(text, n);
    }

    /**
     * The refusal of a string past the caller's {@code maxlen}. {@code atLeast}
     * is the UTF-8 byte length when it was measured, or the char count -- a lower
     * bound of it -- when the string was refused before the measuring pass.
     */
    private static SofabException overMaxlen(int atLeast, int maxlen) {
        return new SofabException(SofabError.ARGUMENT,
                "string of at least " + atLeast + " UTF-8 bytes is above maxlen " + maxlen);
    }

    /**
     * Shortest string the ASCII bulk copy in {@link #writeString} is used for.
     * Below it the char-at-a-time loop is cheaper than the copy's call and bounds
     * checks; the exact crossover is not sharp, and this sits comfortably past it.
     */
    private static final int ASCII_BULK_MIN = 16;

    /** Index of the first char at or above {@code U+0080}, or the length if none. */
    private static int asciiPrefix(String s) {
        int len = s.length();
        int i = 0;
        while (i < len && s.charAt(i) < 0x80) {
            i++;
        }
        return i;
    }

    /**
     * Exact UTF-8 byte length, matching {@link #writeUtf8}. Doubles as the strict
     * UTF-8 validation pass: {@code String} is a Unicode string type, so the only
     * way it can fail to encode to well-formed UTF-8 is an unpaired UTF-16
     * surrogate (MESSAGE_SPEC §8: strings are always strict UTF-8). Running this
     * before {@link #writeString} emits any bytes means an invalid string is
     * rejected without producing partial wire output.
     *
     * <p>{@code from} is the caller's already-scanned ASCII prefix length (see
     * {@link #asciiPrefix}); those chars are one byte each and are not re-examined.
     *
     * @throws SofabException with {@link SofabError#ARGUMENT} on an unpaired surrogate
     */
    private static int utf8Length(String s, int from) throws SofabException {
        int len = s.length();
        int i = from;
        int bytes = i;
        for (; i < len; i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < len
                    && Character.isLowSurrogate(s.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else if (Character.isSurrogate(c)) {
                throw new SofabException(SofabError.ARGUMENT,
                        "invalid UTF-8: unpaired surrogate U+"
                                + Integer.toHexString(c).toUpperCase(java.util.Locale.ROOT)
                                + " at index " + i);
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    /**
     * Emit {@code s} as strict, well-formed UTF-8. {@code n} is the exact byte
     * length already measured by {@link #utf8Length}, which also rejected any
     * unpaired surrogate, so this pass never encounters one; the surrogate branch
     * throws defensively rather than emitting a replacement byte. When the buffer
     * has room for {@code n} bytes they are written with a local cursor and no
     * per-byte bounds/flush check.
     */
    private void writeUtf8(String s, int n) throws IOException {
        int len = s.length();
        int p = offset;
        if (end - p >= n) {
            byte[] b = buffer;
            int i = 0;
            // ASCII run: the common case is one byte per char.
            for (; i < len; i++) {
                char c = s.charAt(i);
                if (c >= 0x80) {
                    break;
                }
                b[p++] = (byte) c;
            }
            for (; i < len; i++) {
                char c = s.charAt(i);
                if (c < 0x80) {
                    b[p++] = (byte) c;
                } else if (c < 0x800) {
                    b[p++] = (byte) (0xC0 | (c >> 6));
                    b[p++] = (byte) (0x80 | (c & 0x3F));
                } else if (Character.isHighSurrogate(c) && i + 1 < len
                        && Character.isLowSurrogate(s.charAt(i + 1))) {
                    int cp = Character.toCodePoint(c, s.charAt(++i));
                    b[p++] = (byte) (0xF0 | (cp >> 18));
                    b[p++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
                    b[p++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
                    b[p++] = (byte) (0x80 | (cp & 0x3F));
                } else if (Character.isSurrogate(c)) {
                    throw new SofabException(SofabError.ARGUMENT,
                            "invalid UTF-8: unpaired surrogate");
                } else {
                    b[p++] = (byte) (0xE0 | (c >> 12));
                    b[p++] = (byte) (0x80 | ((c >> 6) & 0x3F));
                    b[p++] = (byte) (0x80 | (c & 0x3F));
                }
            }
            offset = p;
            return;
        }
        writeUtf8Slow(s);
    }

    /** Buffer-spanning UTF-8 write: per-byte pushes that can flush mid-string. */
    private void writeUtf8Slow(String s) throws IOException {
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                pushByte(c);
            } else if (c < 0x800) {
                pushByte(0xC0 | (c >> 6));
                pushByte(0x80 | (c & 0x3F));
            } else if (Character.isHighSurrogate(c) && i + 1 < len
                    && Character.isLowSurrogate(s.charAt(i + 1))) {
                int cp = Character.toCodePoint(c, s.charAt(++i));
                pushByte(0xF0 | (cp >> 18));
                pushByte(0x80 | ((cp >> 12) & 0x3F));
                pushByte(0x80 | ((cp >> 6) & 0x3F));
                pushByte(0x80 | (cp & 0x3F));
            } else if (Character.isSurrogate(c)) {
                throw new SofabException(SofabError.ARGUMENT,
                        "invalid UTF-8: unpaired surrogate");
            } else {
                pushByte(0xE0 | (c >> 12));
                pushByte(0x80 | ((c >> 6) & 0x3F));
                pushByte(0x80 | (c & 0x3F));
            }
        }
    }

    /**
     * Write a binary blob field.
     *
     * @param id   field id
     * @param data blob bytes
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeBlob(int id, byte[] data) throws IOException {
        writeRawFixlen(id, data, 0, data.length, FixlenType.BLOB);
    }

    /**
     * Write a slice of a byte array as a binary blob field.
     *
     * @param id     field id
     * @param data   backing array
     * @param from   start offset
     * @param length number of bytes
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeBlob(int id, byte[] data, int from, int length) throws IOException {
        if (length < 0) {
            throw new SofabException(SofabError.ARGUMENT, "length " + length);
        }
        writeRawFixlen(id, data, from, length, FixlenType.BLOB);
    }

    // --- array writers ------------------------------------------------------

    /**
     * Widest varint an element of each integer array type can encode to: a
     * zero-extended byte spans two bytes, a short three, an int five, and a
     * {@code long} the full ten — and ZigZag never widens past its own type's
     * bound, since it is a bijection on the same bit width. These are what
     * {@link #bulkRoom} multiplies by, so each writer's bulk path is judged
     * against the room its own elements can actually need.
     */
    private static final int W_BYTE = 2;
    private static final int W_SHORT = 3;
    private static final int W_INT = 5;
    private static final int W_LONG = 10;

    /**
     * Spread the low 56 bits of {@code v} into eight byte lanes, seven payload bits
     * each — the inverse of the decoder's lane gather. Group {@code i} sits at bits
     * {@code [7i, 7i+7)} and belongs at {@code [8i, 8i+7)}.
     *
     * <p>Done by repeated halving rather than one term per group: split 56 bits into
     * two 28-bit halves and open a 4-bit gap, then each half into 14-bit quarters
     * with a 2-bit gap, then each quarter into 7-bit eighths with a 1-bit gap. Three
     * mask/shift/or stages replace eight, which matters because this is the whole
     * cost of encoding a multi-byte varint.
     */
    private static long scatter7(long v) {
        long x = (v & 0x0FFF_FFFFL) | ((v & 0x00FF_FFFF_F000_0000L) << 4);
        x = (x & 0x0000_3FFF_0000_3FFFL) | ((x & 0x0FFF_C000_0FFF_C000L) << 2);
        return (x & 0x007F_007F_007F_007FL) | ((x & 0x3F80_3F80_3F80_3F80L) << 1);
    }

    /**
     * Emit {@code v} as a base-128 varint into {@code b} at {@code p}, returning the
     * next write position. The caller guarantees at least {@link #VARINT_ROOM} bytes
     * of room ({@code end - p >= 10}).
     *
     * <p>Single-byte values — field headers, small scalars, most array elements —
     * take a direct store. Anything longer is assembled whole in a 64-bit register
     * (seven payload bits per lane, continuation bits set, then cleared on the final
     * lane) and written with <b>one</b> eight-byte store, rather than a per-byte
     * loop that pays a test, a shift and a bounds-checked store for every byte. The
     * ninth and tenth bytes of a maximal varint follow individually.
     *
     * <p>The eight-byte store always touches eight bytes even when the varint is
     * shorter, so up to seven scratch bytes can land in the buffer <em>past</em> the
     * new write position. They are never part of the message: the caller advances by
     * the varint's true length, the next write overwrites them, and only
     * {@code [0, bytesUsed())} is ever handed to a sink. The ten-byte room
     * requirement keeps the store inside the buffer.
     */
    private static int putVarint(byte[] b, int p, long v) {
        if ((v & ~0x7FL) == 0) {
            b[p] = (byte) v;
            return p + 1;
        }
        // ceil(bits / 7) where bits = 64 - numberOfLeadingZeros(v); 2..10 here.
        int n = (70 - Long.numberOfLeadingZeros(v)) / 7;
        long w = scatter7(v) | CONT_BITS;
        if (n <= 8) {
            // Clear the continuation bit of the last lane; higher lanes are scratch.
            LE_LONG.set(b, p, w & ~(0x80L << ((n - 1) << 3)));
            return p + n;
        }
        LE_LONG.set(b, p, w);
        long hi = v >>> 56;
        // For n == 10 bit 63 of v is bit 7 of hi, which is exactly the continuation
        // flag the ninth byte needs; for n == 9 it is clear, which is what it needs.
        // Both trailing bytes go out in one two-byte store: the tenth is scratch
        // when n == 9, and the ten-byte room requirement keeps it inside the buffer
        // either way — one bounds check and one branch fewer per maximal varint.
        LE_SHORT.set(b, p + 8, (short) ((hi & 0xFF) | ((hi >>> 7) << 8)));
        return p + n;
    }

    /**
     * Write an array field header (id header then element count). A zero count is
     * valid (§4.7) and yields exactly {@code [ header ][ count = 0 ]}. The count is
     * a Java array's {@code length} at every call site, so it needs no range test:
     * it is non-negative by construction and {@code ARRAY_MAX} is {@code INT32_MAX}.
     */
    private void writeArrayHeader(int id, int wireType, int count) throws IOException {
        writeIdTypeValue(id, wireType, count);
    }

    /**
     * Write the header of a float array: id header, element count and the one-byte
     * {@code fixlen_word} {@code word}.
     *
     * <p>§4.8: a fixlen array always carries its fixlen_word (the shared element
     * subtype/width), even when empty, so an empty fp32 array is distinguishable on the
     * wire from an empty fp64 array.
     */
    private void writeFloatArrayHeader(int id, int count, int word) throws IOException {
        beginField(id);
        long header = ((long) id << 3) | T_FIXLENARRAY;
        int p = offset;
        // Two varints of at most five bytes and the word; FIELD_ROOM also covers the
        // scratch bytes of the second one.
        if (end - p >= FIELD_ROOM) {
            byte[] b = buffer;
            if (((header | count) & ~0x7FL) == 0) {
                // Three bytes, the common case, go out in one store.
                LE_INT.set(b, p, (int) header | (count << 8) | (word << 16));
                offset = p + 3;
                return;
            }
            p = putVarint(b, putVarint(b, p, header), count);
            b[p] = (byte) word;
            offset = p + 1;
            return;
        }
        writeVarint(header);
        writeVarint(count);
        writeVarint(word);
    }

    /**
     * Whether {@code count} elements of at most {@code maxBytes} varint bytes each
     * are certain to fit in what is left of the buffer, so the element loop can run
     * with no per-element room test and no flush check.
     *
     * <p>The bound is not {@code count * maxBytes}: {@link #putVarint} assembles a
     * varint with an eight-byte store and so needs {@link #VARINT_ROOM} bytes of
     * room at <em>every</em> element, the last one included. What must fit is
     * therefore the first {@code count - 1} elements at their worst case plus a full
     * varint's room for the last — which for a {@code long} array is exactly
     * {@code count * 10}, the bound this path has always used.
     */
    private boolean bulkRoom(int count, int maxBytes) {
        return count > 0
                && (long) end - offset >= (long) (count - 1) * maxBytes + VARINT_ROOM;
    }

    /**
     * Write an array of unsigned 8-bit integers (each element zero-extended).
     *
     * @param id   field id
     * @param data elements
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeArrayUnsigned(int id, byte[] data) throws IOException {
        writeArrayHeader(id, T_VARINTARRAY_UNSIGNED, data.length);
        if (bulkRoom(data.length, W_BYTE)) {
            byte[] b = buffer;
            int p = offset;
            for (byte elem : data) {
                p = putVarint(b, p, elem & 0xFFL);
            }
            offset = p;
            return;
        }
        for (byte elem : data) {
            writeVarint(elem & 0xFFL);
        }
    }

    /**
     * Write an array of unsigned 16-bit integers (each element zero-extended).
     *
     * @param id   field id
     * @param data elements
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeArrayUnsigned(int id, short[] data) throws IOException {
        writeArrayHeader(id, T_VARINTARRAY_UNSIGNED, data.length);
        if (bulkRoom(data.length, W_SHORT)) {
            byte[] b = buffer;
            int p = offset;
            for (short elem : data) {
                p = putVarint(b, p, elem & 0xFFFFL);
            }
            offset = p;
            return;
        }
        for (short elem : data) {
            writeVarint(elem & 0xFFFFL);
        }
    }

    /**
     * Write an array of unsigned 32-bit integers (each element zero-extended).
     *
     * @param id   field id
     * @param data elements
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeArrayUnsigned(int id, int[] data) throws IOException {
        writeArrayHeader(id, T_VARINTARRAY_UNSIGNED, data.length);
        if (bulkRoom(data.length, W_INT)) {
            byte[] b = buffer;
            int p = offset;
            for (int elem : data) {
                p = putVarint(b, p, elem & 0xFFFFFFFFL);
            }
            offset = p;
            return;
        }
        for (int elem : data) {
            writeVarint(elem & 0xFFFFFFFFL);
        }
    }

    /**
     * Write an array of unsigned 64-bit integers (each {@code long} treated as an
     * unsigned value).
     *
     * @param id   field id
     * @param data elements
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeArrayUnsigned(int id, long[] data) throws IOException {
        writeArrayHeader(id, T_VARINTARRAY_UNSIGNED, data.length);
        if (bulkRoom(data.length, W_LONG)) {
            byte[] b = buffer;
            int p = offset;
            for (long elem : data) {
                p = putVarint(b, p, elem);
            }
            offset = p;
            return;
        }
        for (long elem : data) {
            writeVarint(elem);
        }
    }

    /**
     * Write an array of signed 8-bit integers.
     *
     * @param id   field id
     * @param data elements
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeArraySigned(int id, byte[] data) throws IOException {
        writeArrayHeader(id, T_VARINTARRAY_SIGNED, data.length);
        if (bulkRoom(data.length, W_BYTE)) {
            byte[] b = buffer;
            int p = offset;
            for (byte elem : data) {
                p = putVarint(b, p, zigzagEncode(elem));
            }
            offset = p;
            return;
        }
        for (byte elem : data) {
            writeVarint(zigzagEncode(elem));
        }
    }

    /**
     * Write an array of signed 16-bit integers.
     *
     * @param id   field id
     * @param data elements
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeArraySigned(int id, short[] data) throws IOException {
        writeArrayHeader(id, T_VARINTARRAY_SIGNED, data.length);
        if (bulkRoom(data.length, W_SHORT)) {
            byte[] b = buffer;
            int p = offset;
            for (short elem : data) {
                p = putVarint(b, p, zigzagEncode(elem));
            }
            offset = p;
            return;
        }
        for (short elem : data) {
            writeVarint(zigzagEncode(elem));
        }
    }

    /**
     * Write an array of signed 32-bit integers.
     *
     * @param id   field id
     * @param data elements
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeArraySigned(int id, int[] data) throws IOException {
        writeArrayHeader(id, T_VARINTARRAY_SIGNED, data.length);
        if (bulkRoom(data.length, W_INT)) {
            byte[] b = buffer;
            int p = offset;
            for (int elem : data) {
                p = putVarint(b, p, zigzagEncode(elem));
            }
            offset = p;
            return;
        }
        for (int elem : data) {
            writeVarint(zigzagEncode(elem));
        }
    }

    /**
     * Write an array of signed 64-bit integers.
     *
     * @param id   field id
     * @param data elements
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeArraySigned(int id, long[] data) throws IOException {
        writeArrayHeader(id, T_VARINTARRAY_SIGNED, data.length);
        if (bulkRoom(data.length, W_LONG)) {
            byte[] b = buffer;
            int p = offset;
            for (long elem : data) {
                p = putVarint(b, p, zigzagEncode(elem));
            }
            offset = p;
            return;
        }
        for (long elem : data) {
            writeVarint(zigzagEncode(elem));
        }
    }

    /**
     * Write an array of 32-bit floats. Each {@code NaN} element is written as the
     * canonical one; see {@link #writeFp32}.
     *
     * @param id   field id
     * @param data elements
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeArrayFp32(int id, float[] data) throws IOException {
        writeFloatArrayHeader(id, data.length, (4 << 3) | FixlenType.FP32.raw());
        int p = offset;
        int n = data.length;
        if ((long) end - p >= (long) n * 4) {
            // The whole payload fits: no element can overflow, so run a tight loop
            // with no per-element room check or flush test.
            storeFloats(buffer, p, data, 0, n);
            offset = p + n * 4;
            return;
        }
        streamFloats(data);
    }

    /**
     * Write an array of 64-bit floats. Each {@code NaN} element is written as the
     * canonical one; see {@link #writeFp64}.
     *
     * @param id   field id
     * @param data elements
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeArrayFp64(int id, double[] data) throws IOException {
        writeFloatArrayHeader(id, data.length, (8 << 3) | FixlenType.FP64.raw());
        int p = offset;
        int n = data.length;
        if ((long) end - p >= (long) n * 8) {
            // The whole payload fits: no element can overflow, so run a tight loop
            // with no per-element room check or flush test.
            storeFloats(buffer, p, data, 0, n);
            offset = p + n * 8;
            return;
        }
        streamFloats(data);
    }

    /** Elements from which a test per pair is cheaper than a test per element. */
    private static final int PAIR_MIN = 8;

    /** Elements from which copying an {@code fp32} array in one go is cheaper. */
    private static final int COPY_MIN = 256;

    /** Elements from which four running sums are cheaper than a test per pair. */
    private static final int SUM_MIN = 80;

    /**
     * Elements of a long array tested for a {@code NaN} at a time: a {@code NaN} costs a
     * second look at its own block only.
     */
    private static final int NAN_BLOCK = 256;

    /**
     * Store {@code n} elements of {@code data} from {@code from} on into {@code b} at
     * {@code p}, each {@code NaN} as the canonical one. The caller has checked the room.
     */
    private static void storeFloats(byte[] b, int p, float[] data, int from, int n) {
        if (n >= COPY_MIN) {
            storeCopied(b, p, data, from, n);
            return;
        }
        if (n >= SUM_MIN) {
            storeSummed(b, p, data, from, n);
            return;
        }
        int i = from;
        int to = from + n;
        if (n >= PAIR_MIN) {
            // One addition and one test for two elements: a sum that a NaN went into
            // is a NaN. Infinities of both signs give one too, which only means that
            // the two elements are tested again.
            for (; i < to - 1; i += 2) {
                float v0 = data[i];
                float v1 = data[i + 1];
                if (Float.isNaN(v0 + v1)) {
                    LE_INT.set(b, p, Float.floatToIntBits(v0));
                    LE_INT.set(b, p + 4, Float.floatToIntBits(v1));
                } else {
                    LE_INT.set(b, p, Float.floatToRawIntBits(v0));
                    LE_INT.set(b, p + 4, Float.floatToRawIntBits(v1));
                }
                p += 8;
            }
        }
        for (; i < to; i++) {
            LE_INT.set(b, p, Float.floatToIntBits(data[i]));
            p += 4;
        }
    }

    /**
     * {@link #storeFloats(byte[], int, float[], int, int)} for one run of middling length:
     * four sums over the run and a single test at the end. The sums are independent, so
     * the additions do not wait for each other.
     */
    private static void storeSummed(byte[] b, int p, float[] data, int from, int n) {
        float s0 = 0;
        float s1 = 0;
        float s2 = 0;
        float s3 = 0;
        int q = p;
        int i = from;
        int to = from + n;
        for (; i < to - 3; i += 4) {
            float v0 = data[i];
            float v1 = data[i + 1];
            float v2 = data[i + 2];
            float v3 = data[i + 3];
            s0 += v0;
            s1 += v1;
            s2 += v2;
            s3 += v3;
            LE_INT.set(b, q, Float.floatToRawIntBits(v0));
            LE_INT.set(b, q + 4, Float.floatToRawIntBits(v1));
            LE_INT.set(b, q + 8, Float.floatToRawIntBits(v2));
            LE_INT.set(b, q + 12, Float.floatToRawIntBits(v3));
            q += 16;
        }
        for (; i < to; i++) {
            float v = data[i];
            s0 += v;
            LE_INT.set(b, q, Float.floatToRawIntBits(v));
            q += 4;
        }
        if (Float.isNaN((s0 + s1) + (s2 + s3))) {
            for (int k = 0; k < n; k++) {
                if (Float.isNaN(data[from + k])) {
                    LE_INT.set(b, p + k * 4, FP32_NAN);
                }
            }
        }
    }

    /**
     * {@link #storeFloats(byte[], int, float[], int, int)} for a long run: copy it in one
     * go, then test it block by block and store again only the {@code NaN} elements.
     *
     * <p>A buffer view is the only way Java offers to copy a {@code float[]} into a
     * {@code byte[]} in one go. It holds no payload and costs the same for every length.
     */
    private static void storeCopied(byte[] b, int p, float[] data, int from, int n) {
        ByteBuffer.wrap(b, p, n * 4).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                .put(data, from, n);
        for (int i = 0; i < n; i += NAN_BLOCK) {
            int len = Math.min(NAN_BLOCK, n - i);
            if (anyNan(b, p + i * 4, len)) {
                for (int k = i; k < i + len; k++) {
                    if (Float.isNaN(data[from + k])) {
                        LE_INT.set(b, p + k * 4, FP32_NAN);
                    }
                }
            }
        }
    }

    /** The one {@code NaN} written for {@code fp32}. */
    private static final int FP32_NAN = 0x7FC0_0000;

    /** The one {@code NaN} written for {@code fp64}. */
    private static final long FP64_NAN = 0x7FF8_0000_0000_0000L;

    /** The sign bits of the two {@code fp32} values in an eight-byte word. */
    private static final long FP32_SIGNS = 0x8000_0000_8000_0000L;

    /**
     * Whether one of the {@code n} {@code fp32} values stored at {@code p} is a
     * {@code NaN}.
     *
     * <p>A {@code NaN} is a pattern above the one of infinity once the sign is
     * cleared, so adding {@code 0x007FFFFF} carries into the sign bit for a
     * {@code NaN} and for nothing else. Two elements are tested at a time, and the
     * results are collected without an early exit, which lets the JIT vectorize the
     * loop.
     */
    private static boolean anyNan(byte[] b, int p, int n) {
        // An odd last element is in no word; the zero high half stays below the bit.
        long seen = (n & 1) == 0 ? 0
                : ((int) LE_INT.get(b, p + (n - 1) * 4) & 0x7FFF_FFFFL) + 0x007F_FFFFL;
        int words = n >> 1;
        for (int i = 0; i < words; i++) {
            seen |= ((long) LE_LONG.get(b, p + i * 8) & ~FP32_SIGNS) + 0x007F_FFFF_007F_FFFFL;
        }
        return (seen & FP32_SIGNS) != 0;
    }

    /**
     * Write an array payload that does not fit what is left of the buffer, as runs of
     * whole elements with one room check each, and byte by byte the element that
     * straddles the buffer end.
     */
    private void streamFloats(float[] data) throws IOException {
        int i = 0;
        while (i < data.length) {
            int p = offset;
            int run = Math.min(data.length - i, (end - p) >> 2);
            storeFloats(buffer, p, data, i, run);
            offset = p + run * 4;
            i += run;
            if (i < data.length) {
                putLe32(Float.floatToIntBits(data[i++]));
            }
        }
    }

    /** The {@code fp64} twin of {@link #storeFloats(byte[], int, float[], int, int)}. */
    private static void storeFloats(byte[] b, int p, double[] data, int from, int n) {
        if (n >= SUM_MIN) {
            for (int i = 0; i < n; i += NAN_BLOCK) {
                storeSummed(b, p + i * 8, data, from + i, Math.min(NAN_BLOCK, n - i));
            }
            return;
        }
        int i = from;
        int to = from + n;
        if (n >= PAIR_MIN) {
            for (; i < to - 1; i += 2) {
                double v0 = data[i];
                double v1 = data[i + 1];
                if (Double.isNaN(v0 + v1)) {
                    LE_LONG.set(b, p, Double.doubleToLongBits(v0));
                    LE_LONG.set(b, p + 8, Double.doubleToLongBits(v1));
                } else {
                    LE_LONG.set(b, p, Double.doubleToRawLongBits(v0));
                    LE_LONG.set(b, p + 8, Double.doubleToRawLongBits(v1));
                }
                p += 16;
            }
        }
        for (; i < to; i++) {
            LE_LONG.set(b, p, Double.doubleToLongBits(data[i]));
            p += 8;
        }
    }

    /**
     * The {@code fp64} twin of {@link #storeSummed(byte[], int, float[], int, int)}, also
     * used block by block for a long run: with one element per word this is cheaper than a
     * copy and a test of the bits.
     */
    private static void storeSummed(byte[] b, int p, double[] data, int from, int n) {
        double s0 = 0;
        double s1 = 0;
        double s2 = 0;
        double s3 = 0;
        int q = p;
        int i = from;
        int to = from + n;
        for (; i < to - 3; i += 4) {
            double v0 = data[i];
            double v1 = data[i + 1];
            double v2 = data[i + 2];
            double v3 = data[i + 3];
            s0 += v0;
            s1 += v1;
            s2 += v2;
            s3 += v3;
            LE_LONG.set(b, q, Double.doubleToRawLongBits(v0));
            LE_LONG.set(b, q + 8, Double.doubleToRawLongBits(v1));
            LE_LONG.set(b, q + 16, Double.doubleToRawLongBits(v2));
            LE_LONG.set(b, q + 24, Double.doubleToRawLongBits(v3));
            q += 32;
        }
        for (; i < to; i++) {
            double v = data[i];
            s0 += v;
            LE_LONG.set(b, q, Double.doubleToRawLongBits(v));
            q += 8;
        }
        if (Double.isNaN((s0 + s1) + (s2 + s3))) {
            for (int k = 0; k < n; k++) {
                if (Double.isNaN(data[from + k])) {
                    LE_LONG.set(b, p + k * 8, FP64_NAN);
                }
            }
        }
    }

    /** The {@code fp64} twin of {@link #streamFloats(float[])}. */
    private void streamFloats(double[] data) throws IOException {
        int i = 0;
        while (i < data.length) {
            int p = offset;
            int run = Math.min(data.length - i, (end - p) >> 3);
            storeFloats(buffer, p, data, i, run);
            offset = p + run * 8;
            i += run;
            if (i < data.length) {
                putLe64(Double.doubleToLongBits(data[i++]));
            }
        }
    }

    // --- sequence writers ---------------------------------------------------

    /**
     * Open a nested sequence with the given field {@code id}, whose header is
     * <b>held back</b> until the sequence turns out to have content. Fields written
     * until the matching close belong to the sequence and form a fresh id scope.
     *
     * <p>MESSAGE_SPEC §2 omits a sequence-typed field whose value equals its
     * declared default, and "not one child was written" is exactly that condition —
     * evaluated per child field, recursively, for free, because the message layer
     * already omits every child equal to its default. A sequence closed with
     * nothing in it therefore emits <b>nothing</b> instead of a two-byte empty
     * frame, and an all-default message becomes the empty byte string.
     *
     * <p>The predicate is never a byte image of the object, so struct padding
     * cannot influence it, and a non-zero nested default is handled by the caller's
     * ordinary per-field test.
     *
     * <p>Held-back ids are encoder <em>state</em>, not buffer content, so a flush
     * can never split a pending run: an output buffer far smaller than the message
     * produces exactly the one-shot bytes.
     *
     * <p>The hold-back reaches the full {@link Sofab#MAX_DEPTH}: the pending run
     * grows on demand, so this encoder is canonical at every legal nesting depth.
     * Bounding the run and framing eagerly beyond the bound is an allowance for
     * heap-free profiles only (CORELIB_PLAN §6), and the JVM is not one.
     *
     * <p>This is the only way to open a sequence. How it closes decides whether a
     * contentless one survives: {@link #writeSequenceEnd()} drops it,
     * {@link #writeSequenceEndKeep()} forces the frame out.
     *
     * @param id field id of the sequence
     * @throws IOException on buffer overflow or sink failure
     * @throws SofabException with {@link SofabError#ARGUMENT} if opening this
     *         sequence would exceed {@link Sofab#MAX_DEPTH} nesting levels, or if
     *         {@code id} is out of range
     */
    public void writeSequenceBeginLazy(int id) throws IOException {
        if (depth >= Sofab.MAX_DEPTH) {
            throw new SofabException(SofabError.ARGUMENT, "sequence nesting exceeds MAX_DEPTH");
        }
        // As in beginField: ID_MAX is INT32_MAX, so the sign test is the whole
        // range check. This opener does not route its header through beginField —
        // it holds it back — so it carries its own.
        if (id < 0) {
            throw new SofabException(SofabError.ARGUMENT, "id " + id);
        }
        if (nPending == 0) {
            // Depth-one hold-back: a scalar, so an encoder whose sequences never
            // nest never allocates the overflow array at all.
            pending0 = id;
            nPending = 1;
        } else {
            // pending[] carries entries two and beyond, and is sized for all of
            // them at construction (§6.6): the depth check above already bounded
            // nPending by MAX_DEPTH, so the slot is always in range.
            pending[nPending - 1] = id;
            nPending++;
        }
        depth++;
    }

    /**
     * Close the most recently opened nested sequence, letting it <b>vanish</b> if
     * it received no content.
     *
     * <p>Use it wherever absence encodes the same value as an empty frame: a
     * {@code struct}/{@code union} field, and an array field whose declared
     * {@code default} is the empty collection (MESSAGE_SPEC §2). Where the frame
     * must be visible, close with {@link #writeSequenceEndKeep()} instead.
     *
     * <p>An end with no matching begin is not rejected here: the encoder writes
     * what it is told and the resulting bytes are then malformed, which is the
     * decoder's verdict to make. Every other port behaves this way; the depth
     * counter simply stops at zero so the {@code MAX_DEPTH} check on begin
     * cannot be fooled by an underflow.
     *
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeSequenceEnd() throws IOException {
        if (nPending != 0) {
            // The innermost open sequence is the last held-back one: drop it,
            // header and end marker both.
            nPending--;
            if (depth > 0) {
                depth--;
            }
            return;
        }
        writeIdType(0, T_SEQUENCE_END);
        if (depth > 0) {
            depth--;
        }
    }

    /**
     * Close the most recently opened nested sequence, <b>keeping</b> its frame even
     * when it received no content.
     *
     * <p>Behaves like a write: it first emits any held-back headers — this frame's
     * and every enclosing one's — and then the end marker, so an empty sequence
     * reaches the wire as {@code begin} + {@code end}.
     *
     * <p>Required wherever the frame carries information beyond its contents:
     * <ul>
     *   <li>a <b>wrapper-array element</b> ({@code struct}/{@code union}/nested
     *       row): element presence is what carries a dynamic array's length —
     *       <em>highest present id + 1</em> (MESSAGE_SPEC §5.1) — so dropping an
     *       all-default element would change the decoded length, not just the
     *       bytes;</li>
     *   <li>an array field already known to <b>differ from a non-empty declared
     *       {@code default}</b>: absence would reconstruct that default, so the
     *       empty frame is the only encoding of "explicitly empty" (§2, §3).</li>
     * </ul>
     *
     * <p>The two failure directions are not symmetric, which is why this is the
     * safe choice when in doubt: using it where {@link #writeSequenceEnd()} would
     * do costs one non-canonical empty frame that a decoder normalizes away, while
     * the reverse silently changes an array's length.
     *
     * @throws IOException on buffer overflow or sink failure
     */
    public void writeSequenceEndKeep() throws IOException {
        if (nPending != 0) {
            commitPending();
        }
        writeIdType(0, T_SEQUENCE_END);
        if (depth > 0) {
            depth--;
        }
    }
}
