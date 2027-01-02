<p align="center"><img src="assets/sofabuffers_logo.png" alt="SofaBuffers" height="140"></p>

# SofaBuffers

<b>Structured Objects For Anyone</b><br>
<i>... so optimized, feels amazing.</i>

[Would you like to know more?](https://github.com/sofa-buffers)

## SofaBuffers Java library

[![CI](https://github.com/sofa-buffers/corelib-java/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/sofa-buffers/corelib-java/actions/workflows/ci.yml)
[![Coverage](https://img.shields.io/endpoint?url=https%3A%2F%2Fraw.githubusercontent.com%2Fsofa-buffers%2Fcorelib-java%2Fbadges%2Fcoverage.json)](https://github.com/sofa-buffers/corelib-java/actions/workflows/ci.yml)
[![Branches](https://img.shields.io/endpoint?url=https%3A%2F%2Fraw.githubusercontent.com%2Fsofa-buffers%2Fcorelib-java%2Fbadges%2Fbranches.json)](https://github.com/sofa-buffers/corelib-java/actions/workflows/ci.yml)
[![Docs](https://img.shields.io/badge/docs-javadoc-blue)](https://sofa-buffers.github.io/corelib-java/)

[GitHub repository](https://github.com/sofa-buffers/corelib-java)

A **dependency-free**, **allocation-light**, **streaming** Java implementation of
the SofaBuffers (*Sofab*) serialization format. Messages of any size are written and
read through small buffers, and the bytes are identical to every other SofaBuffers
library.

It is the runtime for **generated code**, like protobuf-java's `CodedInputStream` /
`CodedOutputStream`: [`sofabgen`](https://github.com/sofa-buffers/generator) emits one
class per message that calls the primitives here. The wire format is specified in the
[SofaBuffers documentation](https://github.com/sofa-buffers/documentation).

### Package name

Maven coordinates `org.sofabuffers:corelib` (version `0.14.0`); the import namespace
is the package `org.sofabuffers.sofab`.

```xml
<dependency>
  <groupId>org.sofabuffers</groupId>
  <artifactId>corelib</artifactId>
  <version>0.14.0</version>
</dependency>
```

### Requirements

- **JDK 17+** (the build targets release 17; CI builds on JDK 17, 21, 25 and the newest release).

### Dependencies

- **Runtime: none** — only the Java standard library.
- **Test-only:** JUnit 5 (Jupiter) and Gson (used to parse `test_vectors.json` with
  exact `u64` precision; never on the runtime classpath).

## Why this design

| Goal | How |
|------|-----|
| Streaming **out** | `OStream` writes into a small caller buffer and calls a `FlushSink` whenever it fills, so a message can exceed the buffer, and even RAM. |
| Streaming **in** | `IStream.feed` takes chunks of any size; a message may split at any byte. |
| Cheap chunking | Only the field or array element cut by a chunk boundary takes the slower byte-wise path; the rest of the chunk is read at full speed. |
| No unnecessary copies | Fields are written straight into your buffer; string and blob payloads are passed on as a range of the input chunk. |
| No per-field allocation | State lives in caller buffers plus two small objects; scalars stay primitive (`long` / `double`). |
| Small footprint | No runtime dependencies; one small object per direction. |
| Type safety | One typed `write` method and one typed `Visitor` callback per field kind. |
| No reflection, no runtime codegen | Plain method calls into a `Visitor`. Works with GraalVM native-image. |
| Canonical output in one pass | `writeSequenceBeginLazy` holds a sequence header back until the sequence has content, without buffering the sub-message. |
| Reserve-offset | `new OStream(buf, offset)` leaves room at the front for a protocol header, saving a copy. |
| Cross-language compatibility | Floats are little-endian by explicit conversion; the shared conformance vectors run in the test suite. |

## Usage

Every encode / decode call can throw `SofabException` (which extends
`IOException`); the snippets below elide `throws IOException`.

### Serialize

Write fields into a caller-owned `byte[]` sized to hold the whole message, then
read the byte count:

```java
import org.sofabuffers.sofab.OStream;

byte[] buf = new byte[64];
OStream os = new OStream(buf);        // caller owns the buffer
os.writeUnsigned(1, 42L);
os.writeSigned(2, -7L);
os.writeString(3, "hi");
int used = os.bytesUsed();            // bytes written to buf
```

### Serialize stream

Give `OStream` a `FlushSink`: each full buffer goes to the sink, and writing resumes
at the buffer's start. `out::write` of any `java.io.OutputStream` is a `FlushSink`:

```java
import java.io.OutputStream;
import org.sofabuffers.sofab.OStream;

OutputStream out = /* a socket, file, ... */;
byte[] window = new byte[16];                       // tiny buffer
OStream os = new OStream(window, 0, out::write);    // FlushSink = out::write
for (int i = 0; i < 1000; i++)
    os.writeUnsigned(i, i);
os.flush();                                         // push the tail
```

A sink may also *take* the buffer, for example to hand it to a zero-copy transport. It
then installs a replacement with `bufferSet` before it returns. The offset given there
reserves header room in the next flushed unit:

```java
byte[][] window = { fresh(16) };                    // fresh() reserves 3 header bytes
OStream[] self = new OStream[1];
OStream os = new OStream(window[0], 3, (data, off, len) -> {
    transport.send(data, off, len);                 // takes the array
    self[0].bufferSet(fresh(16), 3);                // re-arms 3 bytes in the next unit
});
self[0] = os;
```

### Nested sequences

Open a nested message with `writeSequenceBeginLazy(id)`. The closer depends on the
position in the schema, not on the value:

| Position | Closer | A sequence without content |
|---|---|---|
| `struct` / `union` field, array field | `writeSequenceEnd` | is not written |
| `struct`, `union` or array **inside** an array | `writeSequenceEndKeep` | is written as an empty frame |

### Deserialize

Implement a `Visitor` and override only the field kinds you need. Every method
defaults to a no-op, so other fields are skipped.

```java
import org.sofabuffers.sofab.IStream;
import org.sofabuffers.sofab.Visitor;

class My implements Visitor {
    long a, b;
    @Override public void unsigned(int id, long v) { if (id == 1) a = v; }
    @Override public void signed(int id, long v)   { if (id == 2) b = v; }
    // fp32(), fp64(), string(), blob(), arrayBegin(), sequenceBegin(), ... as needed
}
My sink = new My();
new IStream().feed(buf, 0, used, sink);
```

Hooks for generated code and for large fields:

| `Visitor` method | Called |
|---|---|
| `fixlenBegin(id, subtype, total)` | at the length of a string, blob or float, before its payload |
| `arrayBegin(id, kind, count)` | at the element count of an array, before its elements |
| `arrayBulk(id, kind, count)` | for the destination array, which the decoder then fills without a call per element |

### Deserialize stream

`feed` an `IStream` whatever chunks arrive, down to one byte. String and blob payloads
reach the `Visitor` in pieces, each with the field's `total` length and its own
`offset`:

```java
import java.io.InputStream;
import org.sofabuffers.sofab.IStream;

InputStream in = /* a socket, file, ... */;
IStream is = new IStream();
byte[] chunk = new byte[4096];
int n;
while ((n = in.read(chunk)) != -1) {
    is.feed(chunk, 0, n, new Visitor() {
        @Override public void blob(int id, int total, int offset,
                                   byte[] data, int chunkOffset, int chunkLength) {
            // append data[chunkOffset .. chunkOffset+chunkLength) to your sink
        }
    });
}
```

`feed` returns the outcome for the bytes so far, and there is no finish step:

| Outcome | Meaning |
|---|---|
| `COMPLETE` | the bytes end at a field boundary |
| `INCOMPLETE` | the bytes end inside a field or an open sequence; feed more, or treat it as truncation at the end of input |
| `SofabException` with `INVALID_MSG` | malformed message |
| `SofabException` with `LIMIT_EXCEEDED` | a [receiver limit](#receiver-limits) was exceeded |
| `SofabException` with `ARGUMENT` | a destination from `arrayBulk` is too short |

After an exception, every further `feed` throws the same error until `reset()`.

### Code generator

`sofabgen --lang java` emits one class per message:

| Member | Purpose |
|---|---|
| `encode()` | the message as a `byte[]` |
| `decode(byte[])` | the object from one complete buffer |
| `tryDecode(byte[], out)` | the same, returning the `DecodeStatus` |
| `serialize(OStream)` | streaming out: writes the fields into your stream |
| `decoder()` | streaming in: a reader you `feed` chunks |

A hand-written stand-in, with the visitor folded into the message for brevity:

```java
import java.io.IOException;
import java.util.Arrays;
import org.sofabuffers.sofab.*;

// generated by: sofabgen --lang java
final class Point implements Visitor {
    long x, y;
    static final int MAX_SIZE = 32;

    // streaming out: write the fields into a stream the caller owns
    public void serialize(OStream os) throws IOException {
        os.writeSigned(1, x);
        os.writeSigned(2, y);
    }

    // one-shot: serialize into a MAX_SIZE buffer, hand back an exact-size copy
    public byte[] encode() {
        byte[] buf = new byte[MAX_SIZE];
        OStream os = new OStream(buf);
        try { serialize(os); } catch (IOException e) { throw new RuntimeException(e); }
        return Arrays.copyOf(buf, os.bytesUsed());
    }

    // one-shot: the same streaming decode, over one complete buffer
    public static Point decode(byte[] data) throws SofabException {
        Point p = new Point();
        new IStream().feed(data, p);
        return p;
    }

    // streaming in: a reader fed chunks of any size
    public static Decoder decoder() { return new Decoder(); }

    static final class Decoder {
        private final Point p = new Point();
        private final IStream is = new IStream();

        public DecodeStatus feed(byte[] chunk, int off, int len) throws SofabException {
            return is.feed(chunk, off, len, p);  // COMPLETE / INCOMPLETE; a refusal throws
        }

        public Point message() { return p; }
    }

    @Override public void signed(int id, long v) {
        switch (id) { case 1 -> x = v; case 2 -> y = v; default -> { } }
    }
}

Point p = new Point(); p.x = 3; p.y = 4;
byte[] wire = p.encode();
Point got = Point.decode(wire);                 // got.x == 3, got.y == 4

// the streaming half: the same message, one byte at a time
Point.Decoder dec = Point.decoder();
for (byte b : wire) dec.feed(new byte[] { b }, 0, 1);
Point streamed = dec.message();                 // streamed.x == 3, streamed.y == 4
```

### Generated-code support layer

Public helpers that generated code calls from its `Visitor`. The codec itself never
uses them.

| Symbol | Purpose |
|---|---|
| `Seq.placeElem` | put a `string` or `blob` element at the index given by its id |
| `Seq.reserveElem` | create the slot of a `struct`, `union` or nested-array element |
| `Seq.reserveRow`, `reserveRowBytes` … `reserveRowDoubles` | create a matrix row |
| `Seq.checkIndex` | check an element index without creating anything |
| `Seq.ensureCap` | grow a primitive array as its elements arrive |
| `Seq.rowsEqual` | compare two arrays of arrays (or of blobs) row by row, with a comparison you pass |
| `Seq.ARRAY_INIT_CAP`, `Seq.EMPTY_BYTES` … `EMPTY_DOUBLES` | first array reservation, shared empty arrays |
| `Seq.reset`, `Seq.orEmpty`, `Seq.boolsToLongs` | reuse a destination, treat `null` as empty, convert booleans for encoding |
| `PayloadAcc` | join a `string` / `blob` payload that arrives in pieces |
| `Utf8.decode` | validate UTF-8 bytes and build the `String` |
| `Bound` | the limit for one field, see [Receiver limits](#receiver-limits) |
| `Sofab.invalid`, `Sofab.limitExceeded`, `Sofab.argument` | reject a message from inside a `Visitor` callback |
| `OStream.overScratch`, `copyOfBytesUsed` | a per-thread buffer for one-shot encoding |

### Receiver limits

The library has no built-in limits. The caller passes a `Bound` with each call that can
grow memory:

| `Bound` | Use for | Exceeding it |
|---|---|---|
| `Bound.schema(n)` | the schema's `count` or `maxlen` | `INVALID_MSG` |
| `Bound.receiver(n)` | the configured limit of a field without one in the schema | `LIMIT_EXCEEDED` |
| `Bound.SCHEMA_BOUNDED` | a payload whose `maxlen` was already checked; `PayloadAcc` only | – |

`n` must be positive; a missing bound is an `ARGUMENT` error. Create each `Bound` once as
a constant:

```java
private static final Bound TAGS_CAP = Bound.receiver(MAX_DYN_ARRAY_COUNT);
private static final Bound ROWS_COUNT = Bound.schema(8);

Seq.reserveRow(rows, id, TAGS_CAP);    // no count in the schema
Seq.reserveRow(rows, id, ROWS_COUNT);  // count: 8
```

| sofabgen option | Checked in |
|---|---|
| `max_dyn_string_len` | `PayloadAcc.string` |
| `max_dyn_blob_len` | `PayloadAcc.blob` |
| `max_dyn_array_count` | `Seq.placeElem`, `reserveElem`, `reserveRow…`, `checkIndex`; generated code for the element count of a numeric array or matrix row |

## Memory handling

| Buffer | Owner | Must stay valid |
|---|---|---|
| Output `byte[]` | caller | until the message is read or flushed |
| Bytes handed to a `FlushSink` | caller | until the sink returns; copy them, or take the buffer |
| Input chunk | caller | during the `feed` call |
| `string` / `blob` piece in a callback | caller (a range of the input chunk) | until the callback returns; copy what you keep |
| Destination from `arrayBulk` | caller | until the array is complete |

- **Output buffer.** The library never allocates or grows it. Without a sink, a full
  buffer raises `BUFFER_FULL`. A sink only ever receives memory inside the installed
  buffer.
- **`MIN_OUTPUT_BUFFER` is `1`** (`Sofab.MIN_OUTPUT_BUFFER`). It applies to
  `buf.length - offset` of a buffer installed with a sink; a smaller one is refused with
  an `IllegalArgumentException` at the constructor or `bufferSet`. Without a sink there is
  no minimum.
- **Offset.** It applies to one installation. After a flush without `bufferSet`, writing
  resumes at offset 0 of the same buffer.
- **Scratch bytes.** The encoder may write up to seven bytes past `bytesUsed()`, inside
  the buffer. Read only `[0, bytesUsed())`.
- **No wire value decides an allocation in the codec.** `OStream` and `IStream` allocate
  once, in their constructors: about 1 KB per encoder and a fixed state per decoder.
  There is no library-owned buffer for a field cut by a chunk boundary. Use `reset` to
  reuse them. Decoded values land in the fields of your `Visitor` or in the array it
  returns from `arrayBulk`.
- **The support layer allocates** on behalf of generated code: `Seq`, `PayloadAcc`,
  `Utf8` and `OStream.overScratch`.

The one allocation after construction is a pair of buffer views (about 110 bytes) per long
float array:

| Where | From |
|---|---|
| `OStream.writeArrayFp32` | 256 elements |
| `IStream`, float array taken through `arrayBulk` | 64 elements per chunk |

Values the encoder does not write as they are:

- **Strings** are always checked. An unpaired surrogate, or more UTF-8 bytes than the
  `maxlen` of `writeString(id, text, maxlen)`, raises `ARGUMENT` before anything is
  written. So does invalid UTF-8 in `writeFixlen(…, FixlenType.STRING)`.
- **NaN** is always written as `0x7FC00000` (`fp32`) or `0x7FF8000000000000` (`fp64`). Its
  sign and payload are lost.

## Build & test

```bash
mvn -B verify          # compile, run all tests, write the JaCoCo report
mvn -B test            # tests only
```

The tests are in `src/test/java/org/sofabuffers/sofab/` and include the shared
conformance vectors from `assets/`; the run prints how many vectors and checks it
executed. The coverage report is written to `target/site/jacoco/`.

CI also runs the tests on a big-endian machine (s390x, emulated).

### Feature flags

None. The build always contains the full format.

## Benchmarks

```bash
mvn -q compile exec:java -Dexec.mainClass=org.sofabuffers.sofab.bench.Perf   # CPU time per operation
mvn -q compile exec:java -Dexec.mainClass=org.sofabuffers.sofab.bench.Bench  # throughput in MB/s
bash bench/run_callgrind.sh                                                  # instructions per operation (needs valgrind)
```

Workloads and output format are the same for every SofaBuffers library
([BENCH_SPEC](https://github.com/sofa-buffers/documentation/blob/main/BENCH_SPEC.md)).
The instruction counts do not depend on the machine's speed; the other two do.

- The `blob 1MB` rows mostly measure memory bandwidth. Compare them with each other only.
- The instruction count of `encode: blob 1MB one-shot` is higher than that of the
  streamed row because the JVM copies to an unaligned address byte by byte.

Results for all languages are in the [arena](https://github.com/sofa-buffers/arena).
