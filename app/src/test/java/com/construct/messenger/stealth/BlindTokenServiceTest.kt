package com.construct.messenger.stealth

import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.construct_core.PrivacyPassOutcome
import uniffi.construct_core.TokenBatchException

/** How a failed issuance reaches the core's rule; the rule itself is the core's, tested there. */
class BlindTokenServiceTest {

    /**
     * Mutations that redden it: the core's refusal of an answer read as a transport failure; the
     * status code not passed; a failure without a status read as the cap.
     */
    @Test
    fun `a failed issuance is read as the core reads it`() {
        assertEquals(PrivacyPassOutcome.Rejected, BlindTokenService.outcomeOf(TokenBatchException.Refused("issued 0 of 20")))
        assertEquals(PrivacyPassOutcome.RateLimited, BlindTokenService.outcomeOf(StatusException(Status.RESOURCE_EXHAUSTED)))
        assertEquals(PrivacyPassOutcome.Unauthenticated, BlindTokenService.outcomeOf(StatusRuntimeException(Status.UNAUTHENTICATED)))
        assertEquals(
            PrivacyPassOutcome.Disabled,
            BlindTokenService.outcomeOf(StatusException(Status.UNAVAILABLE.withDescription("token issuance not configured"))),
        )
        assertEquals(PrivacyPassOutcome.Transport, BlindTokenService.outcomeOf(StatusException(Status.UNAVAILABLE)))
        assertEquals(PrivacyPassOutcome.Transport, BlindTokenService.outcomeOf(IOException("reset")))
    }
}
