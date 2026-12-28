package com.bulkmate.payments;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.common.api.SortGuard;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.payments.PaymentIntentService.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/payments")
@RequiredArgsConstructor
public class PaymentController {
    private final PaymentIntentService service;
    private final PaymentWebhookService webhook;
    private final Optional<SimulatedPaymentProvider> simulated;

    @GetMapping("/intents")
    public PageResponse<IntentDto> mine(@AuthenticationPrincipal AuthenticatedUser me, Pageable pageable) {
        return service.mine(me.id(), SortGuard.apply(pageable, Map.of("createdAt", "createdAt"), Sort.by(Sort.Direction.DESC, "createdAt")));
    }

    @GetMapping("/intents/{id}")
    public IntentDto get(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return service.get(me, id);
    }

    @GetMapping("/intents/{id}/transactions")
    public List<TransactionDto> transactions(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return service.transactionsOf(me, id);
    }

    @GetMapping("/intents/{id}/refunds")
    public List<RefundDto> refunds(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        return service.refundsOf(me, id);
    }

    /** Starts (or restarts after a failure) a payment attempt for a Mobile Money intent: the participant supplies the phone number to be charged. */
    @PostMapping("/intents/{id}/pay")
    @ResponseStatus(org.springframework.http.HttpStatus.ACCEPTED)
    public IntentDto pay(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody PayRequest r) {
        return service.startPayment(me, id, r);
    }

    public enum Outcome { SUCCESS, FAILURE, SUCCESS_WITHOUT_WEBHOOK }

    public record SimulateRequest(@NotNull Outcome outcome) {}

    public record SimulateResponse(String eventId, String result, String notice) {}

    /** Stands in for the customer completing checkout. Exists only while the SIMULATED provider is enabled. */
    @PostMapping("/intents/{id}/simulate")
    public SimulateResponse simulate(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody SimulateRequest r) {
        SimulatedPaymentProvider sim = simulated.orElseThrow(() -> ApiException.notFound("Endpoint"));
        PaymentIntent i = service.owned(me, id);
        if (i.getProviderReference() == null) throw ApiException.conflict("PAYMENT_NOT_INITIATED", "The payment has not been started with the provider yet");
        if (!SimulatedPaymentProvider.CODE.equals(i.getProviderCode())) throw ApiException.conflict("NOT_SIMULATED", "This payment is not handled by the simulated provider");
        String notice = "SIMULATED: no real money moved";
        if (r.outcome() == Outcome.SUCCESS_WITHOUT_WEBHOOK) {
            sim.settleInLedger(i.getProviderReference(), true);
            return new SimulateResponse(null, "LEDGER_UPDATED_NO_WEBHOOK", notice);
        }
        String eventId = "evt_" + UUID.randomUUID().toString().replace("-", "");
        boolean ok = r.outcome() == Outcome.SUCCESS;
        var signed = ok
                ? sim.signedEvent(eventId, "payment.succeeded", i.getProviderReference(), SimulatedPaymentProvider.txId(i.getProviderReference()) + "_" + eventId.substring(4, 12), i.getAmount(), i.getCurrency(), null)
                : sim.signedEvent(eventId, "payment.failed", i.getProviderReference(), null, i.getAmount(), i.getCurrency(), "card_declined");
        if (ok) sim.settleInLedger(i.getProviderReference(), true);
        var res = webhook.handle(SimulatedPaymentProvider.CODE, signed.body(), Map.of(SimulatedPaymentProvider.SIGNATURE_HEADER, signed.signature()));
        return new SimulateResponse(eventId, res.outcome(), notice);
    }

    /** Public: authenticated by the provider's signature over the raw body, never by a user token. */
    @PostMapping(value = "/webhooks/{provider}", consumes = "*/*")
    public ResponseEntity<PaymentWebhookService.Result> webhook(@PathVariable String provider, @RequestBody byte[] raw,
                                                               jakarta.servlet.http.HttpServletRequest req) {
        Map<String, String> headers = new java.util.HashMap<>();
        for (String n : Collections.list(req.getHeaderNames())) headers.put(n.toLowerCase(), req.getHeader(n));
        return ResponseEntity.ok(webhook.handle(provider.toUpperCase(), raw, headers));
    }
}
