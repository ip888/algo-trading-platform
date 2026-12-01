package com.trading.portfolio;

import com.trading.api.model.BracketOrderResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Fail-closed policy for ambiguous broker acknowledgements.
 * This only tests the acknowledgement gate, not broker fill reconciliation.
 */
@DisplayName("P0 bracket submission safety gate")
class ProfileManagerBracketSubmissionSafetyTest {

    @Test
    void failedBracketMustBlockFallback() {
        assertTrue(ProfileManager.bracketSubmissionUnconfirmed(
            BracketOrderResult.failed("SPY", 1.0, "HTTP timeout")));
    }

    @Test
    void missingBrokerResponseMustBlockFallback() {
        assertTrue(ProfileManager.bracketSubmissionUnconfirmed(null));
    }

    @Test
    void fractionalQuantitiesAreBlockedUntilBrokerStopWorkflowIsVerified() {
        assertTrue(ProfileManager.isFractionalQuantity(0.5));
        assertTrue(ProfileManager.isFractionalQuantity(2.75));
        assertTrue(ProfileManager.isFractionalQuantity(Double.NaN));
        assertTrue(ProfileManager.isFractionalQuantity(0.0));
        assertFalse(ProfileManager.isFractionalQuantity(1.0));
        assertFalse(ProfileManager.isFractionalQuantity(10.0));
    }

    @Test
    void acceptedBracketMayProceedToReconciliation() {
        assertFalse(ProfileManager.bracketSubmissionUnconfirmed(
            BracketOrderResult.withBracket("SPY", 1.0)));
    }

    @Test
    void acceptedUnprotectedEntryCannotProceedAsProtected() {
        assertTrue(ProfileManager.bracketSubmissionUnconfirmed(
            BracketOrderResult.withoutBracket("SPY", 0.5)));
    }

    @Test
    void wholeShareRoundingKeepsSmallAccountsWithinTheirExistingRiskBudget() {
        assertEquals(1.0, ProfileManager.wholeShareQuantity(1.4671937819));
        assertEquals(8.0, ProfileManager.wholeShareQuantity(8.5367594663));
        assertEquals(0.0, ProfileManager.wholeShareQuantity(0.9));
        assertEquals(2.0, ProfileManager.wholeShareQuantity(2.0));
        assertEquals(0.0, ProfileManager.wholeShareQuantity(Double.NaN));
        assertEquals(0.0, ProfileManager.wholeShareQuantity(Double.POSITIVE_INFINITY));
        assertEquals(0.0, ProfileManager.wholeShareQuantity(-1.0));
    }
}
