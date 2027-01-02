/*
 * SofaBuffers Java - Seq.rowsEqual: the default test of an array of arrays or blobs.
 *
 * SPDX-License-Identifier: MIT
 */
package org.sofabuffers.sofab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link Seq#rowsEqual} decides whether a field is written at all (MESSAGE_SPEC §2),
 * so both directions are pinned: equal contents in different objects, and any single
 * difference.
 */
class SeqRowsEqualTest {

    private static List<int[]> rows(int[]... rows) {
        return Arrays.asList(rows);
    }

    private static int[] row(int... values) {
        return values;
    }

    private static final List<int[]> DEFAULT = rows(row(1, 2), row(3), row(4, 5));

    @Test
    void comparesContentsNotIdentity() {
        assertTrue(Seq.rowsEqual(rows(row(1, 2), row(3), row(4, 5)), DEFAULT, Arrays::equals));
        assertTrue(Seq.rowsEqual(
            List.of(new byte[] {1, 2}, new byte[0]), List.of(new byte[] {1, 2}, new byte[0]), Arrays::equals));
        assertTrue(Seq.rowsEqual(
            List.of(List.of("a", "b")), List.of(Arrays.asList("a", "b")), List::equals));
    }

    @Test
    void findsOneDifferenceWhicheverRowHoldsIt() {
        assertFalse(Seq.rowsEqual(rows(row(9, 2), row(3), row(4, 5)), DEFAULT, Arrays::equals));
        assertFalse(Seq.rowsEqual(rows(row(1, 2), row(9), row(4, 5)), DEFAULT, Arrays::equals));
        assertFalse(Seq.rowsEqual(rows(row(1, 2), row(3), row(4, 9)), DEFAULT, Arrays::equals));
        assertFalse(Seq.rowsEqual(rows(row(1, 2), row(3), row(4)), DEFAULT, Arrays::equals));
        assertFalse(Seq.rowsEqual(rows(row(3), row(1, 2), row(4, 5)), DEFAULT, Arrays::equals));
    }

    @Test
    void tellsNoRowFromOneEmptyRow() {
        assertTrue(Seq.rowsEqual(rows(), rows(), Arrays::equals));
        assertFalse(Seq.rowsEqual(rows(row()), rows(), Arrays::equals));
        assertFalse(Seq.rowsEqual(rows(), rows(row()), Arrays::equals));
    }

    @Test
    void leavesTheElementRuleToTheComparison() {
        List<float[]> zero = List.of(new float[] {0.0f});
        assertFalse(Seq.rowsEqual(List.of(new float[] {-0.0f}), zero, Arrays::equals));
        assertTrue(Seq.rowsEqual(List.of(new float[] {0.0f}), zero, Arrays::equals));
    }

    @Test
    void aNullRowCanCountAsAnEmptyOne() {
        List<List<String>> def = List.of(List.of("a"), List.of());
        assertTrue(Seq.rowsEqual(Arrays.asList(List.of("a"), null), def, (x, y) -> Seq.orEmpty(x).equals(y)));
        assertFalse(Seq.rowsEqual(Arrays.asList(null, List.of("a")), def, (x, y) -> Seq.orEmpty(x).equals(y)));
    }

    @Test
    void nests() {
        List<List<int[]>> def = List.of(rows(row(1), row(2)), rows(row(3)));
        assertTrue(Seq.rowsEqual(List.of(rows(row(1), row(2)), rows(row(3))), def,
            (x, y) -> Seq.rowsEqual(x, y, Arrays::equals)));
        assertFalse(Seq.rowsEqual(List.of(rows(row(1), row(2)), rows(row(4))), def,
            (x, y) -> Seq.rowsEqual(x, y, Arrays::equals)));
    }

    @Test
    void callsTheComparisonOnlyAsOftenAsItMust() {
        int[] calls = {0};
        assertFalse(Seq.rowsEqual(List.of(1, 2), List.of(1, 2, 3), (x, y) -> {
            calls[0]++;
            return x.equals(y);
        }));
        assertEquals(0, calls[0]);
        assertFalse(Seq.rowsEqual(List.of(1, 9, 3), List.of(1, 2, 3), (x, y) -> {
            calls[0]++;
            return x.equals(y);
        }));
        assertEquals(2, calls[0]);
    }
}
