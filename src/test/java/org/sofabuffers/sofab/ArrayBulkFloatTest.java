/*
 * SofaBuffers Java - the bulk offer for float arrays (Visitor.arrayBulk).
 *
 * SPDX-License-Identifier: MIT
 */
package org.sofabuffers.sofab;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * A visitor that takes the offer ends up with exactly the bits a visitor that declines
 * it receives one at a time, at every chunking of the input.
 */
class ArrayBulkFloatTest {

    /** Around the length from which the decoder copies in one go, and well past it. */
    private static final int[] LENGTHS = { 1, 2, 3, 5, 63, 64, 65, 129, 1000 };

    /** Declines the offer: collects the bits through the per-element callbacks. */
    private static final class PerElement implements Visitor {
        final List<Object> values = new ArrayList<>();

        @Override
        public void fp32(int id, float value) {
            values.add(Float.floatToRawIntBits(value));
        }

        @Override
        public void fp64(int id, double value) {
            values.add(Double.doubleToRawLongBits(value));
        }
    }

    /** Takes the offer with a destination {@code extra} elements longer than asked for. */
    private static final class Bulk implements Visitor {
        final int extra;
        final List<Object> single = new ArrayList<>();
        final List<ArrayKind> kinds = new ArrayList<>();
        float[] f32;
        double[] f64;
        int end = -1;

        Bulk(int extra) {
            this.extra = extra;
        }

        @Override
        public void fp32(int id, float value) {
            single.add(value);
        }

        @Override
        public void fp64(int id, double value) {
            single.add(value);
        }

        @Override
        public Object arrayBulk(int id, ArrayKind kind, int count) {
            kinds.add(kind);
            if (kind == ArrayKind.FP32) {
                return f32 = new float[count + extra];
            }
            return f64 = new double[count + extra];
        }

        @Override
        public void arrayBulkEnd(int id, int n) {
            assertEquals(-1, end, "one end per array");
            end = n;
        }

        List<Object> bits32(int n) {
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                out.add(Float.floatToRawIntBits(f32[i]));
            }
            return out;
        }

        List<Object> bits64(int n) {
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                out.add(Double.doubleToRawLongBits(f64[i]));
            }
            return out;
        }
    }

    private interface Write {
        void run(OStream os) throws IOException;
    }

    private static byte[] encode(Write w) throws IOException {
        byte[] buf = new byte[1 << 14];
        OStream os = new OStream(buf);
        w.run(os);
        return Arrays.copyOf(buf, os.bytesUsed());
    }

    /** {@code -0.0}, both infinities, subnormals and extremes among plain values. */
    private static float[] floats(int n) {
        float[] special = { -0.0f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
            Float.MIN_VALUE, -Float.MAX_VALUE, Float.NaN };
        float[] a = new float[n];
        for (int i = 0; i < n; i++) {
            a[i] = i % 3 == 1 ? special[i / 3 % special.length] : i * 1.5f - 7;
        }
        return a;
    }

    private static double[] doubles(int n) {
        double[] special = { -0.0, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
            Double.MIN_VALUE, -Double.MAX_VALUE, Double.NaN };
        double[] a = new double[n];
        for (int i = 0; i < n; i++) {
            a[i] = i % 3 == 1 ? special[i / 3 % special.length] : i * 1.5 - 7;
        }
        return a;
    }

    private static DecodeStatus feed(IStream is, byte[] msg, int chunk, Visitor v)
            throws IOException {
        DecodeStatus status = null;
        for (int p = 0; p < msg.length; p += chunk) {
            // At a changing offset, so the payload has every alignment.
            byte[] window = new byte[chunk + 9];
            int off = p % 8;
            int len = Math.min(chunk, msg.length - p);
            System.arraycopy(msg, p, window, off, len);
            status = is.feed(window, off, len, v);
        }
        return status;
    }

    @Test
    void aFillMatchesPerElementDeliveryAtEveryChunkSize() throws IOException {
        for (int n : LENGTHS) {
            byte[] m32 = encode(os -> os.writeArrayFp32(1, floats(n)));
            byte[] m64 = encode(os -> os.writeArrayFp64(1, doubles(n)));
            for (int chunk : new int[] { 1, 2, 3, 4, 5, 7, 8, 9, 64, 517, 1 << 14 }) {
                String what = n + " elements, chunks of " + chunk;

                PerElement one = new PerElement();
                Bulk bulk = new Bulk(0);
                feed(new IStream(), m32, chunk, one);
                assertEquals(DecodeStatus.COMPLETE, feed(new IStream(), m32, chunk, bulk), what);
                assertEquals(one.values, bulk.bits32(n), what);
                assertEquals(n, bulk.end, what);
                assertEquals(List.of(), bulk.single, what);
                assertEquals(List.of(ArrayKind.FP32), bulk.kinds, what);

                one = new PerElement();
                bulk = new Bulk(0);
                feed(new IStream(), m64, chunk, one);
                assertEquals(DecodeStatus.COMPLETE, feed(new IStream(), m64, chunk, bulk), what);
                assertEquals(one.values, bulk.bits64(n), what);
                assertEquals(n, bulk.end, what);
                assertEquals(List.of(), bulk.single, what);
                assertEquals(List.of(ArrayKind.FP64), bulk.kinds, what);
            }
        }
    }

    /** A cut anywhere: the whole elements before it are there, the rest is untouched. */
    @Test
    void aCutMessageIsIncompleteAndCanBeContinued() throws IOException {
        byte[] m32 = encode(os -> os.writeArrayFp32(1, new float[] { 1, 2, 3, 4, 5 }));
        for (int cut = 3; cut < m32.length; cut++) {
            Bulk bulk = new Bulk(0);
            IStream is = new IStream();
            assertEquals(DecodeStatus.INCOMPLETE, is.feed(m32, 0, cut, bulk), "cut " + cut);
            assertEquals(-1, bulk.end, "the array did not end");
            for (int i = 0; i < 5; i++) {
                assertEquals(i < (cut - 3) / 4 ? i + 1 : 0, bulk.f32[i], "cut " + cut);
            }
            assertEquals(DecodeStatus.COMPLETE, is.feed(m32, cut, m32.length - cut, bulk));
            assertArrayEquals(new float[] { 1, 2, 3, 4, 5 }, bulk.f32);
        }
    }

    @Test
    void aLongerDestinationKeepsItsTail() throws IOException {
        for (int n : LENGTHS) {
            Bulk bulk = new Bulk(3);
            new IStream().feed(encode(os -> os.writeArrayFp32(1, floats(n))), bulk);
            assertEquals(n, bulk.end);
            assertArrayEquals(new float[3], Arrays.copyOfRange(bulk.f32, n, n + 3));
        }
    }

    @Test
    void aTooShortDestinationIsRefusedForGood() throws IOException {
        byte[] m32 = encode(os -> os.writeArrayFp32(1, floats(5)));
        byte[] m64 = encode(os -> os.writeArrayFp64(1, doubles(100)));
        for (byte[] msg : List.of(m32, m64)) {
            for (int chunk : new int[] { 1, msg.length }) {
                Bulk bulk = new Bulk(-1);
                IStream is = new IStream();
                SofabException e = assertThrows(SofabException.class,
                        () -> feed(is, msg, chunk, bulk));
                assertEquals(SofabError.ARGUMENT, e.error());
                e = assertThrows(SofabException.class, () -> is.feed(new byte[0], bulk));
                assertEquals(SofabError.ARGUMENT, e.error());
                assertEquals(List.of(), bulk.single);
                assertEquals(-1, bulk.end);
            }
        }
    }

    /** Any type but the matching one is declined, however long or short it is. */
    @Test
    void anotherTypeIsDeclined() throws IOException {
        byte[] m32 = encode(os -> os.writeArrayFp32(1, new float[] { 1, 2 }));
        byte[] m64 = encode(os -> os.writeArrayFp64(1, new double[] { 1, 2 }));
        for (Object dst : new Object[] { new long[9], new int[1], new Object(), new double[1] }) {
            assertEquals(List.of(1f, 2f), declined(m32, dst));
        }
        for (Object dst : new Object[] { new long[9], new int[1], new Object(), new float[1] }) {
            assertEquals(List.of(1d, 2d), declined(m64, dst));
        }
    }

    private static List<Object> declined(byte[] msg, Object dst) throws IOException {
        List<Object> got = new ArrayList<>();
        new IStream().feed(msg, new Visitor() {
            @Override
            public void fp32(int id, float value) {
                got.add(value);
            }

            @Override
            public void fp64(int id, double value) {
                got.add(value);
            }

            @Override
            public Object arrayBulk(int id, ArrayKind kind, int count) {
                return dst;
            }

            @Override
            public void arrayBulkEnd(int id, int n) {
                throw new AssertionError("nothing was taken in bulk");
            }
        });
        return got;
    }

    @Test
    void anEmptyArrayAndAScalarAreNotOffered() throws IOException {
        Bulk bulk = new Bulk(0);
        byte[] msg = encode(os -> {
            os.writeArrayFp32(1, new float[0]);
            os.writeArrayFp64(2, new double[0]);
            os.writeFp32(3, 1.5f);
            os.writeFp64(4, 2.5);
        });
        for (int chunk : new int[] { 1, msg.length }) {
            feed(new IStream(), msg, chunk, bulk);
        }
        assertEquals(List.of(), bulk.kinds);
        assertEquals(List.of(1.5f, 2.5, 1.5f, 2.5), bulk.single);
    }

    /** A scalar behind an array, and the message after an abandoned one, stand alone. */
    @Test
    void theDestinationIsReleased() throws IOException {
        byte[] msg = encode(os -> {
            os.writeArrayFp32(1, new float[] { 1, 2 });
            os.writeFp32(2, 9);
        });
        for (int chunk : new int[] { 1, msg.length }) {
            Bulk bulk = new Bulk(0);
            feed(new IStream(), msg, chunk, bulk);
            assertArrayEquals(new float[] { 1, 2 }, bulk.f32);
            assertEquals(List.of(9f), bulk.single);
        }

        Bulk bulk = new Bulk(0);
        IStream is = new IStream();
        assertEquals(DecodeStatus.INCOMPLETE, is.feed(msg, 0, 8, bulk));
        is.reset();
        byte[] scalar = encode(os -> os.writeFp32(2, 9));
        assertEquals(DecodeStatus.COMPLETE, is.feed(scalar, bulk));
        assertEquals(List.of(9f), bulk.single);
        assertArrayEquals(new float[] { 1, 0 }, bulk.f32);
    }
}
