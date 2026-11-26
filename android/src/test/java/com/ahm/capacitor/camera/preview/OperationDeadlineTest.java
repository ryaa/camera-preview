package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.ahm.capacitor.camera.preview.OperationDeadline.Entry;
import com.ahm.capacitor.camera.preview.OperationDeadline.Kind;
import org.junit.Before;
import org.junit.Test;

/** The start-up budget of a pending start or flip, measured once from admission (GEN-U11). */
public class OperationDeadlineTest {

    private long now;
    private OperationDeadline deadline;

    @Before
    public void setUp() {
        now = 50_000L;
        deadline = new OperationDeadline(() -> now, 10_000L);
    }

    @Test
    public void theDeadlineIsFixedAtAdmission() {
        Entry entry = deadline.admit(Kind.START);

        assertEquals(50_000L, entry.admittedAtMs);
        assertEquals(60_000L, entry.expiresAtMs);
        assertEquals(10_000L, deadline.remainingMs(entry));
        assertTrue(deadline.owns(entry));
        assertSame(entry, deadline.get(Kind.START));
        assertNull(deadline.get(Kind.FLIP));
    }

    @Test
    public void itExpiresExactlyWhenTheBudgetHasPassedAndNotBefore() {
        Entry entry = deadline.admit(Kind.FLIP);

        now += 9_999;
        assertFalse(deadline.isExpired(entry));
        assertEquals(1L, deadline.remainingMs(entry));

        now += 1;
        assertTrue(deadline.isExpired(entry));
        assertEquals(0L, deadline.remainingMs(entry));

        now += 60_000;
        assertEquals("never negative", 0L, deadline.remainingMs(entry));
    }

    @Test
    public void nothingButAdmissionMovesTheExpiry() {
        Entry entry = deadline.admit(Kind.START);
        now += 9_000;

        // There is no method to extend or re-arm an entry; reading it later returns the same one.
        assertSame(entry, deadline.get(Kind.START));
        assertEquals(60_000L, deadline.get(Kind.START).expiresAtMs);
    }

    @Test
    public void aCancelledEntryNeverExpiresAndItsWakeUpOwnsNothing() {
        Entry entry = deadline.admit(Kind.START);

        assertTrue(deadline.cancel(Kind.START));
        assertFalse("cancelling twice reports nothing to cancel", deadline.cancel(Kind.START));

        now += 20_000;
        assertFalse(deadline.owns(entry));
        assertFalse(deadline.isExpired(entry));
        assertFalse(deadline.isArmed(Kind.START));
    }

    @Test
    public void startAndFlipAreIndependent() {
        Entry start = deadline.admit(Kind.START);
        now += 4_000;
        Entry flip = deadline.admit(Kind.FLIP);

        assertNotEquals(start.sequence, flip.sequence);
        assertEquals(60_000L, start.expiresAtMs);
        assertEquals(64_000L, flip.expiresAtMs);

        deadline.cancel(Kind.START);
        assertTrue(deadline.owns(flip));
        now += 6_000;
        assertFalse("the start was cancelled", deadline.isExpired(start));
        assertFalse(deadline.isExpired(flip));
        now += 4_000;
        assertTrue(deadline.isExpired(flip));
    }

    @Test
    public void aLaterAdmissionOfTheSameKindSupersedesTheEarlierWakeUp() {
        Entry first = deadline.admit(Kind.FLIP);
        deadline.cancel(Kind.FLIP);
        now += 2_000;
        Entry second = deadline.admit(Kind.FLIP);

        now += 8_000;
        assertFalse("the first flip's wake-up must not expire the second flip", deadline.isExpired(first));
        assertFalse(deadline.isExpired(second));
        now += 2_000;
        assertTrue(deadline.isExpired(second));
    }

    @Test
    public void cancelAllDisarmsBoth() {
        Entry start = deadline.admit(Kind.START);
        Entry flip = deadline.admit(Kind.FLIP);

        deadline.cancelAll();

        assertFalse(deadline.owns(start));
        assertFalse(deadline.owns(flip));
        assertFalse(deadline.owns(null));
        assertEquals(0L, deadline.remainingMs(null));
    }

    @Test(expected = IllegalArgumentException.class)
    public void aBudgetMustBePositive() {
        new OperationDeadline(() -> 0L, 0L);
    }
}
