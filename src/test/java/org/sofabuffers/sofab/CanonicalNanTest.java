/*
 * SofaBuffers Java - a NaN has one encoding (CORELIB_PLAN §4.6, §6.5).
 *
 * SPDX-License-Identifier: MIT
 */
package org.sofabuffers.sofab;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Every float keeps its exact bits, except {@code NaN}: the encoder writes each one
 * as the canonical pattern, the decoder accepts each one and delivers a {@code NaN}.
 *
 * <p>The shared vectors cannot carry a {@code NaN} (JSON has none), so §6.5 asks every
 * port for this suite: {@code fp32} and {@code fp64}, scalar and array element, encode
 * and decode. The wire is compared as bytes, never as float values.
 */
class CanonicalNanTest {

    /** Pairs of the bits handed to the encoder and the bits expected on the wire. */
    private static final int[][] FP32 = {
        { 0x7FC00000, 0x7FC00000 },   // canonical
        { 0x7FC00001, 0x7FC00000 },   // quiet, with payload
        { 0x7F800001, 0x7FC00000 },   // signaling
        { 0x7FD23456, 0x7FC00000 },   // quiet, with a larger payload
        { 0x7FBFFFFF, 0x7FC00000 },   // signaling, all payload bits
        { 0xFFC00000, 0x7FC00000 },   // negative quiet
        { 0xFF800001, 0x7FC00000 },   // negative signaling
        { 0xFFFFFFFF, 0x7FC00000 },
        { 0x00000000, 0x00000000 },   // +0
        { 0x80000000, 0x80000000 },   // -0
        { 0x7F800000, 0x7F800000 },   // +inf
        { 0xFF800000, 0xFF800000 },   // -inf
        { 0x00000001, 0x00000001 },   // smallest subnormal
        { 0x7F7FFFFF, 0x7F7FFFFF },   // largest finite
        { 0xFF7FFFFF, 0xFF7FFFFF },
    };

    private static final long CANONICAL = 0x7FF8000000000000L;

    private static final long[][] FP64 = {
        { CANONICAL, CANONICAL },
        { 0x7FF8000000000001L, CANONICAL },
        { 0x7FF0000000000001L, CANONICAL },   // signaling, low word only
        { 0x7FF0000100000000L, CANONICAL },   // signaling, high word only
        { 0xFFF8000000000000L, CANONICAL },
        { 0xFFF0000000000001L, CANONICAL },
        { 0xFFFFFFFFFFFFFFFFL, CANONICAL },
        { 0x0000000000000000L, 0x0000000000000000L },
        { 0x8000000000000000L, 0x8000000000000000L },
        { 0x7FF0000000000000L, 0x7FF0000000000000L },
        { 0xFFF0000000000000L, 0xFFF0000000000000L },
        { 0x0000000000000001L, 0x0000000000000001L },
        { 0x7FEFFFFFFFFFFFFFL, 0x7FEFFFFFFFFFFFFFL },
        { 0xFFEFFFFFFFFFFFFFL, 0xFFEFFFFFFFFFFFFFL },
    };

    private interface Body {
        void run(OStream os) throws IOException;
    }

    /** Encode through a sink with a {@code size}-byte buffer. */
    private static byte[] encode(int size, Body body) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        OStream os = new OStream(new byte[size], 0, out::write);
        body.run(os);
        os.flush();
        return out.toByteArray();
    }

    /** Field 1: a scalar fp32 with exactly these payload bits, built without the encoder. */
    private static byte[] scalar32(int bits) {
        return ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) 0x0A).put((byte) 0x20).putInt(bits).array();
    }

    private static byte[] scalar64(long bits) {
        return ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) 0x0A).put((byte) 0x41).putLong(bits).array();
    }

    /** Field 1: an fp32 array of column {@code col} of {@link #FP32}. */
    private static byte[] array32(int col) {
        ByteBuffer b = ByteBuffer.allocate(3 + 4 * FP32.length).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) 0x0D).put((byte) FP32.length).put((byte) 0x20);
        for (int[] p : FP32) {
            b.putInt(p[col]);
        }
        return b.array();
    }

    private static byte[] array64(int col) {
        ByteBuffer b = ByteBuffer.allocate(3 + 8 * FP64.length).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) 0x0D).put((byte) FP64.length).put((byte) 0x41);
        for (long[] p : FP64) {
            b.putLong(p[col]);
        }
        return b.array();
    }

    private static final int[] BUFFER_SIZES = { Sofab.MIN_OUTPUT_BUFFER, 7, 64, 1024 };

    @Test
    void scalarsAreWrittenCanonically() throws IOException {
        for (int size : BUFFER_SIZES) {
            for (int[] p : FP32) {
                float v = Float.intBitsToFloat(p[0]);
                String what = Integer.toHexString(p[0]) + ", buffer " + size;
                assertArrayEquals(scalar32(p[1]), encode(size, os -> os.writeFp32(1, v)), what);
                byte[] raw = Arrays.copyOfRange(scalar32(p[0]), 2, 6);
                assertArrayEquals(scalar32(p[1]),
                        encode(size, os -> os.writeFixlen(1, raw, 0, 4, FixlenType.FP32)), what);
            }
            for (long[] p : FP64) {
                double v = Double.longBitsToDouble(p[0]);
                String what = Long.toHexString(p[0]) + ", buffer " + size;
                assertArrayEquals(scalar64(p[1]), encode(size, os -> os.writeFp64(1, v)), what);
                byte[] raw = Arrays.copyOfRange(scalar64(p[0]), 2, 10);
                assertArrayEquals(scalar64(p[1]),
                        encode(size, os -> os.writeFixlen(1, raw, 0, 8, FixlenType.FP64)), what);
            }
        }
    }

    @Test
    void aTwoByteHeaderTakesTheSameRule() throws IOException {
        byte[] f32 = encode(64, os -> os.writeFp32(16, Float.intBitsToFloat(0xFF800001)));
        assertArrayEquals(scalar32(0x7FC00000), withShortHeader(f32));
        byte[] f64 = encode(64, os -> os.writeFp64(16, Double.longBitsToDouble(0xFFF0000000000001L)));
        assertArrayEquals(scalar64(CANONICAL), withShortHeader(f64));
    }

    /** Replace the two header bytes of field 16 with the one of field 1. */
    private static byte[] withShortHeader(byte[] wire) {
        byte[] out = Arrays.copyOfRange(wire, 1, wire.length);
        out[0] = 0x0A;
        return out;
    }

    @Test
    void arrayElementsAreWrittenCanonically() throws IOException {
        float[] f32 = new float[FP32.length];
        double[] f64 = new double[FP64.length];
        for (int i = 0; i < f32.length; i++) {
            f32[i] = Float.intBitsToFloat(FP32[i][0]);
        }
        for (int i = 0; i < f64.length; i++) {
            f64[i] = Double.longBitsToDouble(FP64[i][0]);
        }
        for (int size : BUFFER_SIZES) {
            assertArrayEquals(array32(1), encode(size, os -> os.writeArrayFp32(1, f32)), "buffer " + size);
            assertArrayEquals(array64(1), encode(size, os -> os.writeArrayFp64(1, f64)), "buffer " + size);
        }
    }

    /** One NaN at any position of an array, long or short, changes that element only. */
    @Test
    void aNanIsFoundAtEveryPosition() throws IOException {
        for (int n : new int[] { 1, 5, 7, 8, 9, 79, 80, 81, 127, 128, 129, 255, 256, 257, 1001 }) {
            for (int at = 0; at < n; at = nextPosition(at, n)) {
                float[] f32 = new float[n];
                double[] f64 = new double[n];
                ByteBuffer w32 = ByteBuffer.allocate(4 * n).order(ByteOrder.LITTLE_ENDIAN);
                ByteBuffer w64 = ByteBuffer.allocate(8 * n).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < n; i++) {
                    f32[i] = i == at ? Float.intBitsToFloat(0xFF800001) : i - 2.5f;
                    f64[i] = i == at ? Double.longBitsToDouble(0xFFF0000000000001L) : i - 2.5;
                    w32.putInt(i == at ? 0x7FC00000 : Float.floatToRawIntBits(f32[i]));
                    w64.putLong(i == at ? CANONICAL : Double.doubleToRawLongBits(f64[i]));
                }
                for (int size : new int[] { Sofab.MIN_OUTPUT_BUFFER, 7, 64, 9000 }) {
                    String what = n + " elements, NaN at " + at + ", buffer " + size;
                    assertArrayEquals(w32.array(),
                            tail(4 * n, encode(size, os -> os.writeArrayFp32(1, f32))), what);
                    assertArrayEquals(w64.array(),
                            tail(8 * n, encode(size, os -> os.writeArrayFp64(1, f64))), what);
                }
            }
        }
    }

    /** Every position of a short array; of a long one the block borders and the ends. */
    private static int nextPosition(int at, int n) {
        if (n < 100 || at % 256 < 2 || at % 256 >= 254 || at >= n - 3) {
            return at + 1;
        }
        return Math.min(at + 63, Math.min(at / 256 * 256 + 254, n - 2));
    }

    /**
     * Many lengths and all kinds of values, a {@code NaN} in every block of the
     * long ones: each element comes out as the element alone would.
     */
    @Test
    void everyLengthEncodesLikeItsElements() throws IOException {
        for (int n = 0; n <= 600; n++) {
            float[] f32 = new float[n];
            double[] f64 = new double[n];
            ByteBuffer w32 = ByteBuffer.allocate(4 * n).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer w64 = ByteBuffer.allocate(8 * n).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < n; i++) {
                int[] p32 = FP32[(i * 7 + n) % FP32.length];
                long[] p64 = FP64[(i * 7 + n) % FP64.length];
                f32[i] = Float.intBitsToFloat(p32[0]);
                f64[i] = Double.longBitsToDouble(p64[0]);
                w32.putInt(p32[1]);
                w64.putLong(p64[1]);
            }
            for (int size : new int[] { 1500, 9000 }) {
                assertArrayEquals(w32.array(),
                        tail(4 * n, encode(size, os -> os.writeArrayFp32(1, f32))), "fp32 x" + n);
                assertArrayEquals(w64.array(),
                        tail(8 * n, encode(size, os -> os.writeArrayFp64(1, f64))), "fp64 x" + n);
            }
        }
    }

    /**
     * A sum of these values is a {@code NaN} although none of them is one: the encoder
     * may look twice, but the bits stay.
     */
    @Test
    void infinitiesOfBothSignsKeepTheirBits() throws IOException {
        for (int n : new int[] { 5, 8, 79, 80, 127, 128, 301, 1001 }) {
            checkWithoutNan(n);
        }
    }

    private static void checkWithoutNan(int n) throws IOException {
        float[] f32 = new float[n];
        double[] f64 = new double[n];
        ByteBuffer w32 = ByteBuffer.allocate(4 * n).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer w64 = ByteBuffer.allocate(8 * n).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < n; i++) {
            int b32 = FP32[FP32.length - 1 - i % 7][0];
            long b64 = FP64[FP64.length - 1 - i % 7][0];
            f32[i] = Float.intBitsToFloat(b32);
            f64[i] = Double.longBitsToDouble(b64);
            w32.putInt(b32);
            w64.putLong(b64);
        }
        for (int size : BUFFER_SIZES) {
            assertArrayEquals(w32.array(), tail(4 * n, encode(size, os -> os.writeArrayFp32(1, f32))));
            assertArrayEquals(w64.array(), tail(8 * n, encode(size, os -> os.writeArrayFp64(1, f64))));
        }
    }

    private static byte[] tail(int n, byte[] wire) {
        return Arrays.copyOfRange(wire, wire.length - n, wire.length);
    }

    /** The payload is taken from {@code from}, and an exactly sized buffer still fits it. */
    @Test
    void rawBytesAreReadAtTheirOffset() throws IOException {
        byte[] data = new byte[16];
        Arrays.fill(data, (byte) 0x55);
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(3, 0x7F800001);
        byte[] out = new byte[6];
        new OStream(out).writeFixlen(1, data, 3, 4, FixlenType.FP32);
        assertArrayEquals(scalar32(0x7FC00000), out);
        b.putLong(5, 0xFFF0000100000000L);
        out = new byte[10];
        new OStream(out).writeFixlen(1, data, 5, 8, FixlenType.FP64);
        assertArrayEquals(scalar64(CANONICAL), out);
    }

    /** A blob is opaque: bytes that would be a NaN pass through as they are. */
    @Test
    void aBlobIsNotInspected() throws IOException {
        byte[] nan = { 1, 0, (byte) 0x80, (byte) 0xFF };
        byte[] want = { 0x0A, 0x23, 1, 0, (byte) 0x80, (byte) 0xFF };
        assertArrayEquals(want, encode(64, os -> os.writeBlob(1, nan)));
        assertArrayEquals(want, encode(64, os -> os.writeFixlen(1, nan, 0, 4, FixlenType.BLOB)));
    }

    /** Collects each decoded element. */
    private static final class Capture implements Visitor {
        final float[] f32 = new float[FP32.length];
        final double[] f64 = new double[FP64.length];
        int n32;
        int n64;

        @Override public void fp32(int id, float value) {
            f32[n32++] = value;
        }

        @Override public void fp64(int id, double value) {
            f64[n64++] = value;
        }
    }

    private static Capture decode(byte[] wire, int chunk) throws IOException {
        Capture c = new Capture();
        IStream is = new IStream();
        DecodeStatus status = null;
        for (int p = 0; p < wire.length; p += chunk) {
            status = is.feed(Arrays.copyOfRange(wire, p, Math.min(wire.length, p + chunk)), c);
        }
        assertEquals(DecodeStatus.COMPLETE, status);
        return c;
    }

    private static void check32(int[] pattern, float got) throws IOException {
        if ((pattern[0] & 0x7FFFFFFF) > 0x7F800000) {
            assertTrue(Float.isNaN(got), Integer.toHexString(pattern[0]));
        } else {
            assertEquals(pattern[0], Float.floatToRawIntBits(got));
        }
        assertArrayEquals(scalar32(pattern[1]), encode(64, os -> os.writeFp32(1, got)));
    }

    private static void check64(long[] pattern, double got) throws IOException {
        if ((pattern[0] & Long.MAX_VALUE) > 0x7FF0000000000000L) {
            assertTrue(Double.isNaN(got), Long.toHexString(pattern[0]));
        } else {
            assertEquals(pattern[0], Double.doubleToRawLongBits(got));
        }
        assertArrayEquals(scalar64(pattern[1]), encode(64, os -> os.writeFp64(1, got)));
    }

    @Test
    void everyPatternIsAcceptedOnDecode() throws IOException {
        for (int chunk : new int[] { 1, 1024 }) {
            for (int[] p : FP32) {
                check32(p, decode(scalar32(p[0]), chunk).f32[0]);
            }
            for (long[] p : FP64) {
                check64(p, decode(scalar64(p[0]), chunk).f64[0]);
            }
            Capture c = decode(array32(0), chunk);
            assertEquals(FP32.length, c.n32);
            for (int i = 0; i < FP32.length; i++) {
                check32(FP32[i], c.f32[i]);
            }
            c = decode(array64(0), chunk);
            assertEquals(FP64.length, c.n64);
            for (int i = 0; i < FP64.length; i++) {
                check64(FP64[i], c.f64[i]);
            }
        }
    }
}
