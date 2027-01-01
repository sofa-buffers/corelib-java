/*
 * SofaBuffers Java - the growth geometry of the wrapper-array helpers.
 *
 * SPDX-License-Identifier: MIT
 */
package org.sofabuffers.sofab;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.Test;

/**
 * Filling an array must not cost O(n²) copies (CORELIB_PLAN §7.2 item 8): twice the
 * elements allocate about twice the bytes, not four times.
 */
class SeqGrowthAllocationTest {
    private static final int N = 4096;
    private static final Bound CAP = Bound.receiver(1 << 20);

    private static long allocated(IntConsumer fill, int n) {
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long least = Long.MAX_VALUE;
        for (int i = 0; i < 5; i++) {
            long before = bean.getThreadAllocatedBytes(Thread.currentThread().getId());
            fill.accept(n);
            least = Math.min(least, bean.getThreadAllocatedBytes(Thread.currentThread().getId()) - before);
        }
        return least;
    }

    private static double ratio(IntConsumer fill) {
        assumeTrue(ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean b
                && b.isThreadAllocatedMemorySupported(), "this JVM does not count allocations per thread");
        return (double) allocated(fill, 2 * N) / allocated(fill, N);
    }

    private interface Reserve<T> {
        void at(List<T> out, int id);
    }

    /** One element after the other, and only the last one. */
    private static <T> void assertLinear(String what, Reserve<T> reserve) {
        double dense = ratio(n -> {
            List<T> out = new ArrayList<>();
            for (int id = 0; id < n; id++) reserve.at(out, id);
        });
        double sparse = ratio(n -> reserve.at(new ArrayList<>(), n - 1));
        assertTrue(dense < 3, what + ", every element: twice the elements cost " + dense + " times the bytes");
        assertTrue(sparse < 3, what + ", last element only: twice the elements cost " + sparse + " times the bytes");
    }

    @Test
    void elementsAndRowsGrowLinearly() {
        SeqGrowthAllocationTest.<String>assertLinear("placeElem", (o, id) -> Seq.placeElem(o, id, "", "x", CAP));
        SeqGrowthAllocationTest.<Object>assertLinear("reserveElem", (o, id) -> Seq.reserveElem(o, id, Object::new, CAP));
        SeqGrowthAllocationTest.<List<String>>assertLinear("reserveRow", (o, id) -> Seq.reserveRow(o, id, CAP));
        SeqGrowthAllocationTest.<byte[]>assertLinear("reserveRowBytes", (o, id) -> Seq.reserveRowBytes(o, id, 1, CAP));
        SeqGrowthAllocationTest.<short[]>assertLinear("reserveRowShorts", (o, id) -> Seq.reserveRowShorts(o, id, 1, CAP));
        SeqGrowthAllocationTest.<int[]>assertLinear("reserveRowInts", (o, id) -> Seq.reserveRowInts(o, id, 1, CAP));
        SeqGrowthAllocationTest.<long[]>assertLinear("reserveRowLongs", (o, id) -> Seq.reserveRowLongs(o, id, 1, CAP));
        SeqGrowthAllocationTest.<float[]>assertLinear("reserveRowFloats", (o, id) -> Seq.reserveRowFloats(o, id, 1, CAP));
        SeqGrowthAllocationTest.<double[]>assertLinear("reserveRowDoubles", (o, id) -> Seq.reserveRowDoubles(o, id, 1, CAP));
    }

    /** The measurement tells the two apart: growing by one slot each time fails it. */
    @Test
    void growingByOneSlotIsDetected() {
        double ratio = ratio(n -> {
            int[] a = {};
            for (int id = 0; id < n; id++) a = Arrays.copyOf(a, id + 1);
        });
        assertTrue(ratio > 3.5, "quadratic growth measured as " + ratio);
    }
}
