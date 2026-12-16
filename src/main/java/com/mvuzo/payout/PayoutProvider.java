package com.mvuzo.payout;

import java.math.BigDecimal;
import java.util.UUID;

/** A bank or payment partner that can send money instantly (for example over PayShap). */
// This is an interface: it only says WHAT a payment partner must be able to do, not HOW.
// FakePayoutProvider is the pretend bank used in the demo; a real bank would be another class.
public interface PayoutProvider {

    /** idempotencyKey is the payout id: sending the same payout twice must not pay twice. */
    // Everything the bank needs to know to send one payment
    // lenderId says whose account pays: that lender's own account, or the employer's when it's null.
    // Mvuzo has no account of its own in between.
    record Instruction(UUID idempotencyKey, BigDecimal amount, String accountHolder, String bankName,
                       String accountLast4, String reference, UUID lenderId) {}

    // The employer paying a lender back, straight from one account to the other
    record Repayment(UUID idempotencyKey, BigDecimal amount, UUID employerId, UUID lenderId, String reference) {}

    /** Returns the provider's reference. The final result arrives later on the webhook. */
    // Ask the bank to send the money (the bank tells us later whether it worked)
    String send(Instruction instruction);

    // Ask the bank to pay a lender back; works the same way, with the result on the webhook
    String repayLender(Repayment repayment);
}
