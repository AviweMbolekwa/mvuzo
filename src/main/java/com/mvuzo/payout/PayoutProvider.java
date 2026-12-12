package com.mvuzo.payout;

import java.math.BigDecimal;
import java.util.UUID;

/** A bank or payment partner that can send money instantly (for example over PayShap). */
public interface PayoutProvider {

    /** idempotencyKey is the payout id: sending the same payout twice must not pay twice. */
    record Instruction(UUID idempotencyKey, BigDecimal amount, String accountHolder, String bankName,
                       String accountLast4, String reference) {}

    /** Returns the provider's reference. The final result arrives later on the webhook. */
    String send(Instruction instruction);
}
