package com.bank.vam.service.payables;

import com.bank.vam.dto.TransactionDto;
import com.bank.vam.dto.payables.PayablesDto.*;
import com.bank.vam.exception.BusinessException;
import com.bank.vam.fx.deal.FxPaymentService;
import com.bank.vam.fx.deal.Side;
import com.bank.vam.exception.ResourceNotFoundException;
import com.bank.vam.entity.Transaction;
import com.bank.vam.entity.VirtualAccount;
import com.bank.vam.entity.hierarchy.LegalEntity;
import com.bank.vam.entity.party.Party;
import com.bank.vam.entity.party.PartyBankAccount;
import com.bank.vam.entity.payables.Payable;
import com.bank.vam.entity.payables.Payable.*;
import com.bank.vam.entity.treasury.NettingEntry;
import com.bank.vam.entity.treasury.PaymentRequest;
import com.bank.vam.repository.TransactionRepository;
import com.bank.vam.repository.VirtualAccountRepository;
import com.bank.vam.repository.hierarchy.LegalEntityRepository;
import com.bank.vam.repository.party.PartyRepository;
import com.bank.vam.repository.payables.PayableRepository;
import com.bank.vam.repository.treasury.PaymentRequestRepository;
import com.bank.vam.service.TransactionService;
import com.bank.vam.service.pobo.PoboEnrolmentService;
import com.bank.vam.service.treasury.NettingService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * PayablesService - Phase 2 Enhanced with POBO, Intercompany & Netting Support
 * 
 * Provides business logic for:
 * - Payable CRUD with entity context
 * - POBO by enrolment: the owning entity's enrolment for the payable currency decides (no request/approval)
 * - Intercompany payable management
 * - Netting cycle integration
 * - Statistics and reporting
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PayablesService {

    private final PayableRepository payableRepository;
    private final PartyRepository partyRepository;
    private final VirtualAccountRepository virtualAccountRepository;
    private final TransactionRepository transactionRepository;
    private final PaymentRequestRepository paymentRequestRepository;
    private final TransactionService transactionService;
    private final com.bank.vam.config.MarketProfileProperties marketProfile;
    private final NettingService nettingService;
    private final LegalEntityRepository legalEntityRepository;
    private final PoboEnrolmentService poboEnrolments;
    private final FxPaymentService fxPayments;
    private final com.bank.vam.repository.receivables.ReceivableRepository receivableRepository;
    private final com.bank.vam.service.treasury.FxRateService fxRateService;
    private final com.bank.vam.repository.party.PartyBankAccountRepository partyBankAccountRepository;

    // TODO: Inject these when available
    // private final IhbUnifiedService ihbService;
    // private final IntercompanyRechargeService rechargeService;

    // ========================================================================
    // CRUD OPERATIONS
    // ========================================================================

    @Transactional
    public PayableResponse createPayable(CreatePayableRequest request) {
        log.info("Creating payable for corporate: {}, owning entity: {}", 
            request.getCorporateId(), request.getOwningEntityId());

        // Generate payable number
        String payableNumber = generatePayableNumber(request.getCorporateId());

        // Build payable entity
        Payable payable = Payable.builder()
            .payableNumber(payableNumber)
            .corporateId(request.getCorporateId())
            .programId(request.getProgramId())
            .virtualAccountId(request.getVirtualAccountId())
            // Phase 2: Entity context
            .owningEntityId(request.getOwningEntityId())
            .owningEntityCode(request.getOwningEntityCode())
            .owningEntityName(request.getOwningEntityName())
            // Phase 2: Party integration
            .partyId(request.getPartyId())
            .partyBankAccountId(request.getPartyBankAccountId())
            // Vendor info (legacy)
            .vendorId(request.getVendorId())
            .vendorName(request.getVendorName())
            .vendorAccount(request.getVendorAccount())
            .vendorBank(request.getVendorBank())
            .vendorBankCode(request.getVendorBankCode())
            .vendorReference(request.getVendorReference())
            // Invoice details
            .invoiceNumber(request.getInvoiceNumber())
            .externalReference(request.getExternalReference())
            .payableType(request.getPayableType() != null ? 
                PayableType.valueOf(request.getPayableType()) : PayableType.INVOICE)
            // Amounts
            .currencyCode(request.getCurrencyCode() != null ? request.getCurrencyCode() : marketProfile.getDefaultCurrency())
            .grossAmount(request.getGrossAmount() != null ? request.getGrossAmount() : BigDecimal.ZERO)
            .discountAmount(request.getDiscountAmount() != null ? request.getDiscountAmount() : BigDecimal.ZERO)
            .taxAmount(request.getTaxAmount() != null ? request.getTaxAmount() : BigDecimal.ZERO)
            .withholdingTax(request.getWithholdingTax() != null ? request.getWithholdingTax() : BigDecimal.ZERO)
            // Dates
            .invoiceDate(request.getInvoiceDate() != null ? request.getInvoiceDate() : LocalDate.now())
            .receivedDate(request.getReceivedDate() != null ? request.getReceivedDate() : LocalDate.now())
            .dueDate(request.getDueDate())
            .paymentTermsDays(request.getPaymentTermsDays())
            // Hierarchy
            .hierarchyNodeId(request.getHierarchyNodeId())
            .hierarchyPath(request.getHierarchyPath())
            // Phase 2: Intercompany
            .isIntercompany(request.getIsIntercompany() != null ? request.getIsIntercompany() : false)
            .counterpartyEntityId(request.getCounterpartyEntityId())
            .counterpartyEntityCode(request.getCounterpartyEntityCode())
            .counterpartyEntityName(request.getCounterpartyEntityName())
            // Phase 2: Payment route
            .paymentRoute(request.getPaymentRoute() != null ? 
                PaymentRoute.valueOf(request.getPaymentRoute()) : PaymentRoute.DIRECT)
            // Scheduling
            .scheduledDate(request.getScheduledDate())
            .paymentPriority(request.getPaymentPriority() != null ? 
                PaymentPriority.valueOf(request.getPaymentPriority()) : PaymentPriority.NORMAL)
            .paymentMethod(request.getPaymentMethod() != null ? 
                PaymentMethod.valueOf(request.getPaymentMethod()) : null)
            .paymentChannel(request.getPaymentChannel() != null ? 
                PaymentChannel.valueOf(request.getPaymentChannel()) : null)
            // Approval
            .approvalRequired(request.getApprovalRequired() != null ? request.getApprovalRequired() : true)
            .approvalLevel(request.getApprovalLevel() != null ? request.getApprovalLevel() : 1)
            // A new payable is a draft or awaits approval; approval is its own step (approvePayable).
            .status(requestedStatus(request.getStatus(), PayableStatus.DRAFT))
            .paymentStatus(PaymentStatus.UNPAID)
            .nettingStatus(NettingStatus.NOT_INCLUDED)
            // Metadata
            .description(request.getDescription())
            .notes(request.getNotes())
            .createdBy(request.getCreatedBy())
            .payDirectly(Boolean.TRUE.equals(request.getPayDirectly()))
            .build();

        BigDecimal netAmount = netOf(payable);
        payable.setNetAmount(netAmount);
        payable.setOutstandingAmount(netAmount);

        // Auto-set netting eligible for IC payables
        if (Boolean.TRUE.equals(payable.getIsIntercompany())) {
            payable.setNettingEligible(true);
            payable.setPaymentRoute(PaymentRoute.INTERCOMPANY);
            payable.setPayableType(PayableType.INTERCOMPANY);
        }
        applyPoboRoute(payable, LocalDate.now());

        // Validate party if provided
        if (request.getPartyId() != null) {
            enrichFromParty(payable, request.getPartyId());
        }
        if (payable.getStatus() == PayableStatus.PENDING_APPROVAL) {
            requireSubmittable(payable);
        }

        Payable saved = payableRepository.save(payable);
        log.info("Created payable: {} for entity: {}", saved.getPayableNumber(), saved.getOwningEntityCode());

        return mapToResponse(saved);
    }

    @Transactional(readOnly = true)
    public PayableResponse getPayable(UUID payableId) {
        Payable payable = payableRepository.findById(payableId)
            .orElseThrow(() -> new RuntimeException("Payable not found: " + payableId));
        return mapToResponse(payable);
    }

    /**
     * Update an existing payable's editable fields.
     * Only DRAFT/REJECTED payables can be edited -- anything already submitted
     * for approval or beyond has moved past the point where a silent field
     * change would be safe.
     */
    @Transactional
    public PayableResponse updatePayable(UUID payableId, UpdatePayableRequest request) {
        log.info("Updating payable {}", payableId);

        Payable payable = payableRepository.findById(payableId)
            .orElseThrow(() -> new RuntimeException("Payable not found: " + payableId));

        if (payable.getStatus() != PayableStatus.DRAFT && payable.getStatus() != PayableStatus.REJECTED) {
            throw new RuntimeException("Only DRAFT or REJECTED payables can be edited. Current status: " + payable.getStatus());
        }

        if (request.getInvoiceNumber() != null) payable.setInvoiceNumber(request.getInvoiceNumber());
        if (request.getExternalReference() != null) payable.setExternalReference(request.getExternalReference());
        if (request.getVendorReference() != null) payable.setVendorReference(request.getVendorReference());
        if (request.getVirtualAccountId() != null) payable.setVirtualAccountId(request.getVirtualAccountId());
        if (request.getOwningEntityId() != null) {
            payable.setOwningEntityId(request.getOwningEntityId());
            payable.setOwningEntityCode(request.getOwningEntityCode());
            payable.setOwningEntityName(request.getOwningEntityName());
        }
        if (request.getPayDirectly() != null) payable.setPayDirectly(request.getPayDirectly());
        if (request.getPartyId() != null) {
            payable.setPartyId(request.getPartyId());
            payable.setVendorId(request.getPartyId());
        }
        if (request.getPartyBankAccountId() != null) payable.setPartyBankAccountId(request.getPartyBankAccountId());
        if (request.getVendorName() != null) payable.setVendorName(request.getVendorName());
        if (request.getVendorAccount() != null) payable.setVendorAccount(request.getVendorAccount());
        if (request.getVendorBank() != null) payable.setVendorBank(request.getVendorBank());
        if (request.getCurrencyCode() != null) payable.setCurrencyCode(request.getCurrencyCode());
        if (request.getInvoiceDate() != null) payable.setInvoiceDate(request.getInvoiceDate());
        if (request.getDueDate() != null) payable.setDueDate(request.getDueDate());
        if (request.getPaymentTermsDays() != null) payable.setPaymentTermsDays(request.getPaymentTermsDays());
        if (request.getHierarchyNodeId() != null) payable.setHierarchyNodeId(request.getHierarchyNodeId());
        if (request.getHierarchyPath() != null) payable.setHierarchyPath(request.getHierarchyPath());
        if (request.getPaymentPriority() != null) payable.setPaymentPriority(PaymentPriority.valueOf(request.getPaymentPriority()));
        if (request.getPaymentMethod() != null) payable.setPaymentMethod(PaymentMethod.valueOf(request.getPaymentMethod()));
        if (request.getPaymentChannel() != null) {
            payable.setPaymentChannel(PaymentChannel.valueOf(request.getPaymentChannel()));
            // A schedule date belongs to the Scheduled channel; switching away drops it.
            if (payable.getPaymentChannel() != PaymentChannel.SCHEDULED) payable.setScheduledDate(null);
        }
        if (request.getScheduledDate() != null) payable.setScheduledDate(request.getScheduledDate());
        if (request.getDescription() != null) payable.setDescription(request.getDescription());
        if (request.getNotes() != null) payable.setNotes(request.getNotes());

        if (request.getGrossAmount() != null) payable.setGrossAmount(request.getGrossAmount());
        if (request.getDiscountAmount() != null) payable.setDiscountAmount(request.getDiscountAmount());
        if (request.getTaxAmount() != null) payable.setTaxAmount(request.getTaxAmount());
        if (request.getWithholdingTax() != null) payable.setWithholdingTax(request.getWithholdingTax());

        // Recompute net/outstanding from whatever amount fields are now on the payable
        BigDecimal netAmount = netOf(payable);
        payable.setNetAmount(netAmount);
        payable.setOutstandingAmount(netAmount);

        applyPoboRoute(payable, LocalDate.now());

        if (request.getStatus() != null) payable.setStatus(requestedStatus(request.getStatus(), payable.getStatus()));
        if (payable.getStatus() == PayableStatus.PENDING_APPROVAL) requireSubmittable(payable);

        if (request.getUpdatedBy() != null) payable.setUpdatedBy(request.getUpdatedBy());
        payable.setUpdatedAt(LocalDateTime.now());

        Payable saved = payableRepository.save(payable);
        log.info("Updated payable: {}", saved.getPayableNumber());

        return mapToResponse(saved);
    }

    @Transactional(readOnly = true)
    public PayableListResponse getPayablesByEntity(UUID owningEntityId, int page, int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by("createdAt").descending());
        Page<Payable> payablePage = payableRepository.findByOwningEntityId(owningEntityId, pageable);
        return mapToListResponse(payablePage);
    }

    @Transactional(readOnly = true)
    public PayableListResponse searchPayables(PayableSearchRequest request) {
        Pageable pageable = PageRequest.of(
            request.getPage(), 
            request.getSize(),
            Sort.by(Sort.Direction.fromString(request.getSortOrder() != null ? request.getSortOrder() : "desc"),
                    request.getSortBy() != null ? request.getSortBy() : "createdAt")
        );

        // A search is always scoped to one corporate — never every corporate's payables.
        if (request.getCorporateId() == null) {
            throw new BusinessException("corporateId is required (X-Corporate-Id header)");
        }
        Page<Payable> payablePage = payableRepository.searchPayables(
            request.getCorporateId(),
            request.getOwningEntityId(),
            request.getStatus() != null ? PayableStatus.valueOf(request.getStatus()) : null,
            request.getPaymentRoute() != null ? PaymentRoute.valueOf(request.getPaymentRoute()) : null,
            request.getIsIntercompany(),
            request.getNettingEligible(),
            request.getSearchTerm(),
            pageable
        );
        return mapToListResponse(payablePage);
    }

    // ========================================================================
    // POBO BY ENROLMENT (spec docs/specs/pobo-in-house-bank.md R4-R7, D3-D7)
    // ========================================================================

    /**
     * How each payable would be paid today: POBO from its owner's enrolment (payer, payment account, the IHB current
     * account's headroom and the refusal when the amount is over it), or directly with the reason. No fee (D10).
     */
    @Transactional(readOnly = true)
    public List<PaymentRoutePreview> getPoboPreview(PoboPreviewRequest request) {
        if (request.getPayableIds() == null || request.getPayableIds().isEmpty()) {
            throw new BusinessException("Choose the payables to preview");
        }
        LocalDate today = LocalDate.now();
        return payableRepository.findAllById(request.getPayableIds()).stream().map(p -> {
            PoboEnrolmentService.Route route = poboRoute(p, today);
            PaymentRoutePreview.PaymentRoutePreviewBuilder b = PaymentRoutePreview.builder()
                .payableId(p.getId())
                .payableNumber(p.getPayableNumber())
                .amount(p.getNetAmount())
                .currencyCode(p.getCurrencyCode());
            if (route == null) {
                return b.route(PaymentRoute.DIRECT.name()).reason(directReason(p, today)).build();
            }
            // Cross-currency (ihb-fx R9/R10): the settle-currency amount at the price T would get now, booking nothing.
            BigDecimal settle = null;
            String refusal = null;
            String needsQuote = null;
            try {
                settle = !route.crossCurrency() ? p.getNetAmount() : fxPayments.preview(route.paymentVa(),
                    p.getCurrencyCode(), p.getNetAmount(), FxPaymentService.Instruction.AT_MARKET.forPayable(p.getId())).debitAmount();
                refusal = route.refusal(settle);
            } catch (BusinessException e) {
                // Above the live-price limit is not a refusal: paying hands it to treasury to negotiate (ihb-fx D7).
                if ("FX_PAYMENT_NEEDS_QUOTE".equals(e.getCode())) needsQuote = e.getMessage();
                else refusal = e.getMessage();
            }
            return b.route(PaymentRoute.POBO.name())
                .payerEntityCode(route.payer().getEntityCode())
                .payerEntityName(route.payer().getEntityName())
                .paymentVaNumber(route.paymentVa().getVaNumber())
                .paymentVaName(route.paymentVa().getVaName())
                .ihbCurrentVaNumber(route.ihbCurrent().getVaNumber())
                .headroom(route.headroom())
                .settleCurrency(route.ihbCurrent().getCurrencyCode())
                .settleAmount(settle)
                .refusal(refusal)
                .fxNeedsQuote(needsQuote)
                .build();
        }).collect(Collectors.toList());
    }

    // ========================================================================
    // PHASE 1: EXECUTE PAYMENT (DIRECT - Uses TransactionService.makePayment)
    // ========================================================================

    /**
     * Execute direct payment for a payable using the standard transaction flow.
     *
     * This follows the proper transaction architecture:
     * - Source VA → Settlement VA → Shadow VA → CBS (for real money movement)
     * - Proper 4-leg accounting
     * - Fee calculation and posting
     * - Shadow VA triggers CBS integration
     *
     * Flow:
     * 1. Validate payable is in APPROVED status
     * 2. Validate source VA exists
     * 3. Create PaymentRequest record for tracking
     * 4. Use TransactionService.makePayment for proper transaction flow
     * 5. Generate pain.001 XML for payment gateway
     * 6. Update payable status to PAID
     *
     * @param request Payment execution request
     * @return Response with transaction ID and pain.001 reference
     */
    @Transactional(noRollbackFor = NeedsNegotiatedRate.class)
    public PaymentExecutionResponse executePayment(PaymentExecutionRequest request) {
        log.info("Executing payment for payable: {}", request.getPayableId());

        Payable payable = payableRepository.findById(request.getPayableId())
            .orElseThrow(() -> new ResourceNotFoundException("Payable not found: " + request.getPayableId()));

        // Validate payable can be paid
        if (!payable.canBePaid()) {
            throw new BusinessException("Payable cannot be paid. Status: " + payable.getStatus() +
                ", Payment Status: " + payable.getPaymentStatus());
        }

        // The enrolment on the payment date decides (spec R4-R6): POBO from it, else the payable's own account.
        PoboEnrolmentService.Route pobo = applyPoboRoute(payable, LocalDate.now());

        // Validate source VA exists
        if (pobo == null && payable.getVirtualAccountId() == null) {
            throw new BusinessException("Payable has no source Virtual Account assigned. " +
                "Please select a source account when creating the payable.");
        }

        VirtualAccount sourceVa = pobo != null ? pobo.ihbCurrent()
            : virtualAccountRepository.findById(payable.getVirtualAccountId())
                .orElseThrow(() -> new ResourceNotFoundException("Source VA not found: " + payable.getVirtualAccountId()));
        // Not enrolled but paying from an IHB current account: the in-house posting, paid by the account's treasury link.
        boolean inHouse = pobo != null || Boolean.TRUE.equals(sourceVa.getIhbParticipant());
        VirtualAccount legacyPayer = null;
        if (pobo == null && inHouse) {
            if (sourceVa.getTreasuryPoolVaId() == null) {
                throw new BusinessException("IHB Current Account " + sourceVa.getVaNumber() +
                    " has no Treasury Settlement VA configured. Cannot execute POBO payment.");
            }
            UUID treasuryLink = sourceVa.getTreasuryPoolVaId();
            legacyPayer = virtualAccountRepository.findById(treasuryLink)
                .orElseThrow(() -> new ResourceNotFoundException("Treasury paying account not found: " + treasuryLink));
        }
        // The pain.001 needs these: refuse before any money moves, not after. Through the in-house posting (D6) the
        // treasury centre is the debtor with the IBAN of the bank account the posting debits and the subsidiary as
        // ultimate debtor; otherwise the paying account's IBAN, never a VA id.
        PoboEnrolmentService.PainDebtor onBehalf = pobo != null ? poboEnrolments.painDebtor(pobo)
            : legacyPayer != null ? poboEnrolments.inHouseDebtor(sourceVa, legacyPayer, transactionService.payoutShadow(legacyPayer))
            : null;
        String debtorIban = onBehalf != null ? onBehalf.iban() : poboEnrolments.debtorIban(sourceVa);
        String debtorBic = onBehalf != null && onBehalf.bic() != null ? onBehalf.bic() : debtorAgentBic();
        Supplier supplier = supplier(payable);

        // A payable in another currency than its account is converted first (a rate locked on screen, a booked deal,
        // or for files the live price); the legs then debit the converted amount in the account's currency. POBO in
        // the IHB account's currency needs none; cross-currency POBO is covered by the treasury on its payment account
        // (ihb-fx D3), the IHB headroom checked on the settle-currency amount first (R9). All before anything is
        // marked or recorded, so a refusal leaves the payable APPROVED (D6).
        // Unattended (at market, or POBO with nothing chosen), the deals hedging this payable are drawn first (R6).
        FxPaymentService.Instruction requestedFx = FxPaymentService.Instruction.of(request.getFxPriceId(),
            request.getFxQuoteId(), request.getFxDealId(), request.getFxDeals(), request.getFxAtMarket())
            .forPayable(payable.getId());
        // ihb-fx D7: nothing chosen and what T's deals leave is above the live-price limit -> treasury negotiates.
        // Asked before converting (needsQuote books and dooms nothing); the flag commits with the refusal
        // (noRollbackFor), the payable stays APPROVED, and treasury's accept pays it here with its quote id.
        if (pobo != null && pobo.crossCurrency() && requestedFx.quoteId() == null && requestedFx.priceId() == null
                && requestedFx.draws().isEmpty()) {
            String why = fxPayments.needsQuote(pobo.paymentVa(), payable.getCurrencyCode(), payable.getNetAmount(), Side.BUY,
                payable.getId());
            if (why != null) {
                payable.setFxStatus(Payable.AWAITING_FX);
                payable.setFxStatusReason(why);
                payableRepository.save(payable);
                throw new NeedsNegotiatedRate("Needs a negotiated rate: " + why + ". It waits under Awaiting FX on "
                    + pobo.payer().getEntityCode() + "'s POBO tab");
            }
        }
        FxPaymentService.Conversion fx = pobo != null ? pobo.cover(fxPayments, payable.getNetAmount(), requestedFx)
            : fxPayments.convert(sourceVa, payable.getCurrencyCode(), payable.getNetAmount(), requestedFx);
        BigDecimal debit = fx == null ? payable.getNetAmount() : fx.debitAmount();

        // Generate payment reference
        String paymentRef = "PMT-" + System.currentTimeMillis();
        String pain001MsgId = "PAIN001-" + paymentRef;

        // Mark payable as being processed
        payable.setStatus(PayableStatus.PROCESSING);
        UUID batchId = UUID.randomUUID();
        payable.setPaymentBatchId(batchId);
        payable.setPaymentChannel(request.getPaymentChannel() != null ?
            PaymentChannel.valueOf(request.getPaymentChannel()) : PaymentChannel.DIRECT);
        payable.setPaymentMethod(request.getPaymentMethod() != null ?
            PaymentMethod.valueOf(request.getPaymentMethod()) : PaymentMethod.BANK_TRANSFER);

        // 1. Create PaymentRequest record for tracking
        PaymentRequest paymentRequest = createPaymentRequest(payable, paymentRef, pain001MsgId, request);
        if (pobo != null) paymentRequest.setSourceVaId(pobo.paymentVa().getId()); // the account the money leaves from
        PaymentRequest savedPaymentRequest = paymentRequestRepository.save(paymentRequest);
        log.info("Created PaymentRequest: {} for payable: {}", savedPaymentRequest.getId(), payable.getPayableNumber());

        // 2. Execute payment via TransactionService
        // =====================================================================
        // ROUTING:
        // - Enrolled owner + currency, not opted out (POBO by enrolment): the subsidiary's IHB current account bears
        //   the cost, the enrolment's payment account pays; IHB credit limit checked first (D7), no fee (D10).
        // - Not enrolled, but paying from an IHB current account: the in-house posting as before, with the payer
        //   from the account's treasury link (treasuryPoolVaId) -- how existing in-house payments run.
        // - Otherwise: regular payment from the payable's own account.
        // =====================================================================
        Transaction debitTxn;

        if (inHouse) {
            UUID payerVaId = pobo != null ? pobo.paymentVa().getId() : legacyPayer.getId();
            TransactionDto.PoboPaymentRequest poboRequest = TransactionDto.PoboPaymentRequest.builder()
                .ownerVaId(sourceVa.getId())   // IHB Current Account (subsidiary bears cost)
                .payerVaId(payerVaId)          // treasury account that makes the payment
                .amount(debit)
                .valueDate(payable.getScheduledDate() != null ? payable.getScheduledDate() : LocalDate.now())
                .description("POBO Payment for " + (payable.getInvoiceNumber() != null ?
                    "Invoice: " + payable.getInvoiceNumber() : payable.getPayableNumber()))
                .channel(mapPaymentChannel(payable.getPaymentChannel()))
                .beneficiaryName(payable.getVendorName())
                .beneficiaryAccount(payable.getVendorAccount())
                .beneficiaryBankSwift(payable.getVendorBankCode())
                .beneficiaryBankName(payable.getVendorBank())
                .payableId(payable.getId())
                .riskNote(request.getRiskNote())
                .build();

            // 6-leg when the account has its in-house links; it falls back to 4-leg itself otherwise
            debitTxn = transactionService.makeIhb6LegPoboPayment(poboRequest);

            payable.setPaymentRoute(PaymentRoute.POBO);
            payable.setPoboTransactionRef(debitTxn.getReferenceNumber());
            log.info("POBO payment executed: Owner={}, Payer={}, Amount={}, TxnRef={}, byEnrolment={}",
                sourceVa.getVaNumber(), payerVaId, payable.getNetAmount(), debitTxn.getReferenceNumber(), pobo != null);
        } else {
            // Regular payment flow
            TransactionDto.PaymentRequest paymentTxnRequest = TransactionDto.PaymentRequest.builder()
                .fromVaId(sourceVa.getId())
                .amount(debit)
                .valueDate(payable.getScheduledDate() != null ? payable.getScheduledDate() : LocalDate.now())
                .description("Payment for " + (payable.getInvoiceNumber() != null ?
                    "Invoice: " + payable.getInvoiceNumber() : payable.getPayableNumber()))
                .channel(mapPaymentChannel(payable.getPaymentChannel()))
                .beneficiaryName(payable.getVendorName())
                .beneficiaryAccount(payable.getVendorAccount())
                .beneficiaryBankSwift(payable.getVendorBankCode())
                .beneficiaryBankName(payable.getVendorBank())
                .payableId(payable.getId())
                .riskNote(request.getRiskNote())
                .build();

            debitTxn = transactionService.makePayment(paymentTxnRequest);
        }
        if (fx != null && pobo != null) {
            transactionService.settlePoboFx(fx, debitTxn, pobo.paymentVa());
        } else if (fx != null) {
            fxPayments.settle(fx, debitTxn, sourceVa);
        }
        log.info("Transaction created via TransactionService: {} for VA: {}",
            debitTxn.getReferenceNumber(), sourceVa.getVaNumber());

        // Link transaction to payment request
        savedPaymentRequest.setTransactionId(debitTxn.getId());
        paymentRequestRepository.save(savedPaymentRequest);

        // 3. Generate pain.001 XML
        // DbtrAcct/Ccy is the paying account's currency (AED for a EUR payment converted on an AED account), not the payable's.
        String debtorCcy = (pobo != null ? pobo.paymentVa() : legacyPayer != null ? legacyPayer : sourceVa).getCurrencyCode();
        String pain001Xml = generatePain001ForPayable(payable, pain001MsgId, onBehalf, debtorIban, debtorBic, debtorCcy, supplier);

        // Update PaymentRequest with XML
        savedPaymentRequest.setPain001Xml(pain001Xml);
        savedPaymentRequest.setStatus(PaymentRequest.PaymentRequestStatus.SUBMITTED);
        paymentRequestRepository.save(savedPaymentRequest);

        // 4. Mark payable as paid
        payable.recordPayment(payable.getNetAmount());
        payable.setUpdatedBy(request.getExecutedBy());
        payableRepository.save(payable);

        // The money moved before the request was even marked SUBMITTED above, and the payable is now
        // settled, so the request is finished. Without this it stayed SUBMITTED for ever: every
        // payment_requests row in the database read SUBMITTED, and markCompleted/markProcessing/
        // markRejected on the entity had no callers at all. markCompleted also records the
        // transaction reference and completedAt, which were left null on every row.
        savedPaymentRequest.markCompleted(debitTxn.getReferenceNumber());
        paymentRequestRepository.save(savedPaymentRequest);

        // Reload source VA to get updated balance
        sourceVa = virtualAccountRepository.findById(sourceVa.getId()).orElse(sourceVa);

        log.info("Payment executed for payable: {} with ref: {}, transaction: {}",
            payable.getPayableNumber(), paymentRef, debitTxn.getId());

        return PaymentExecutionResponse.builder()
            .payableId(payable.getId())
            .payableNumber(payable.getPayableNumber())
            .paymentReference(debitTxn.getReferenceNumber())
            .paymentRequestId(savedPaymentRequest.getId())
            .transactionId(debitTxn.getId())
            .pain001MessageId(pain001MsgId)
            .pain001Xml(pain001Xml)
            .amount(payable.getNetAmount())
            .currencyCode(payable.getCurrencyCode())
            .sourceVaId(sourceVa.getId())
            .sourceVaNumber(sourceVa.getVaNumber())
            .balanceAfter(sourceVa.getCurrentBalance())
            .status("EXECUTED")
            .executedAt(LocalDateTime.now())
            .executedBy(request.getExecutedBy())
            .build();
    }

    /**
     * Map Payable PaymentChannel to TransactionService channel string.
     * PaymentChannel in Payable is: DIRECT, BATCH, SCHEDULED, IMMEDIATE
     * TransactionService expects: SWIFT, RTGS, SEPA, ACH, LOCAL_CLEARING
     */
    private String mapPaymentChannel(PaymentChannel channel) {
        if (channel == null) return "LOCAL_CLEARING";
        // Payable.PaymentChannel is about timing (DIRECT, BATCH, SCHEDULED, IMMEDIATE)
        // For actual payment routing, we default to LOCAL_CLEARING
        // In a full implementation, PaymentMethod (BANK_TRANSFER, SWIFT, etc.) would drive this
        switch (channel) {
            case DIRECT:
            case BATCH:
            case SCHEDULED:
            case IMMEDIATE:
            default:
                return "LOCAL_CLEARING";
        }
    }

    /**
     * Create a PaymentRequest entity for tracking the payment lifecycle.
     */
    private PaymentRequest createPaymentRequest(Payable payable, String paymentRef, String pain001MsgId,
                                                 PaymentExecutionRequest request) {
        return PaymentRequest.builder()
            .requestNumber(paymentRef)
            .payableId(payable.getId())
            .payableNumber(payable.getPayableNumber())
            .corporateId(payable.getCorporateId())
            .owningEntityId(payable.getOwningEntityId())
            .owningEntityCode(payable.getOwningEntityCode())
            .sourceVaId(payable.getVirtualAccountId())
            .beneficiaryName(payable.getVendorName())
            .beneficiaryAccount(payable.getVendorAccount())
            .beneficiaryBank(payable.getVendorBank())
            .beneficiaryBankCode(payable.getVendorBankCode())
            .amount(payable.getNetAmount())
            .currencyCode(payable.getCurrencyCode())
            .paymentChannel(request.getPaymentChannel() != null ? request.getPaymentChannel() : "BANK_TRANSFER")
            .paymentMethod(request.getPaymentMethod() != null ? request.getPaymentMethod() : "WIRE")
            .pain001MessageId(pain001MsgId)
            .remittanceInfo(payable.getInvoiceNumber() != null ?
                "Invoice: " + payable.getInvoiceNumber() : payable.getDescription())
            .requestedDate(LocalDate.now())
            .valueDate(payable.getScheduledDate() != null ? payable.getScheduledDate() : LocalDate.now())
            .priority(payable.getPaymentPriority() != null ? payable.getPaymentPriority().name() : "NORMAL")
            .status(PaymentRequest.PaymentRequestStatus.PENDING)
            .createdBy(request.getExecutedBy())
            .createdAt(LocalDateTime.now())
            .build();
    }

    /**
     * Execute batch payment for multiple payables.
     */
    @Transactional
    public BatchPaymentExecutionResponse executeBatchPayment(BatchPaymentExecutionRequest request) {
        log.info("Executing batch payment for {} payables", request.getPayableIds().size());

        String batchRef = "BATCH-" + System.currentTimeMillis();
        List<PaymentExecutionResponse> results = new ArrayList<>();
        int successCount = 0;
        int failedCount = 0;
        BigDecimal totalAmount = BigDecimal.ZERO;
        String currencyCode = "AED";

        for (UUID payableId : request.getPayableIds()) {
            try {
                PaymentExecutionRequest execRequest = PaymentExecutionRequest.builder()
                    .payableId(payableId)
                    .paymentChannel(request.getPaymentChannel())
                    .paymentMethod(request.getPaymentMethod())
                    .executedBy(request.getExecutedBy())
                    .build();

                PaymentExecutionResponse result = executePayment(execRequest);
                results.add(result);
                successCount++;
                totalAmount = totalAmount.add(result.getAmount());
                currencyCode = result.getCurrencyCode();

            } catch (Exception e) {
                log.error("Failed to execute payment for payable: {}", payableId, e);
                results.add(PaymentExecutionResponse.builder()
                    .payableId(payableId)
                    .status("FAILED")
                    .errorMessage(e.getMessage())
                    .build());
                failedCount++;
            }
        }

        log.info("Batch payment completed: {} success, {} failed", successCount, failedCount);

        return BatchPaymentExecutionResponse.builder()
            .batchReference(batchRef)
            .results(results)
            .successCount(successCount)
            .failedCount(failedCount)
            .totalAmount(totalAmount)
            .currencyCode(currencyCode)
            .executedAt(LocalDateTime.now())
            .build();
    }

    /**
     * Generate pain.001 (CustomerCreditTransferInitiation) XML for a payable.
     * ISO 20022 pain.001.001.09 format.
     */
    /** This bank's BIC, the pain.001 debtor agent; refused rather than a placeholder when unset. */
    /** The creditor side of a payable's pain.001: the supplier's real name and bank account. */
    record Supplier(String name, String account, boolean iban, String bic, String bankName) {
    }

    private static final java.util.regex.Pattern IBAN = java.util.regex.Pattern.compile("[A-Z]{2}\\d{2}[A-Z0-9]{11,30}");

    /**
     * The supplier's bank account chosen on the payable ({@code partyBankAccountId}), else the account recorded on it
     * (a file row's creditor account); refused before any money moves when there is none, never a placeholder.
     */
    private Supplier supplier(Payable p) {
        PartyBankAccount a = p.getPartyBankAccountId() != null
            ? partyBankAccountRepository.findById(p.getPartyBankAccountId()).orElse(null) : null;
        String iban = a != null ? blankToNull(a.getIban()) : null;
        String account = a != null ? (iban != null ? iban : blankToNull(a.getAccountNumber())) : blankToNull(p.getVendorAccount());
        if (account == null) {
            throw new BusinessException("Not available: " + p.getPayableNumber() + " has no supplier bank account");
        }
        account = account.replace(" ", "");
        String name = blankToNull(p.getVendorName()) != null ? p.getVendorName().trim() : a != null ? blankToNull(a.getHolderName()) : null;
        if (name == null) {
            throw new BusinessException("Not available: " + p.getPayableNumber() + " has no supplier name");
        }
        return new Supplier(name, account, a != null ? iban != null : IBAN.matcher(account).matches(),
            blankToNull(a != null ? a.getBankCode() : p.getVendorBankCode()), blankToNull(a != null ? a.getBankName() : p.getVendorBank()));
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private String debtorAgentBic() {
        String bic = marketProfile.getActiveHomeBankBic();
        if (bic == null || bic.isBlank()) {
            throw new BusinessException("Not available: no home bank BIC configured for the debtor agent");
        }
        return bic;
    }

    /**
     * pain.001.001.09 for a payable: one transaction in one PmtInf. Paid on behalf ({@code onBehalf} set, D6): the
     * treasury centre is initiating party and debtor, and the subsidiary is UltmtDbtr at PmtInf level, after DbtrAgt
     * (the schema's place there; it covers the PmtInf's one transaction). Remittance carries the invoice number.
     */
    private String generatePain001ForPayable(Payable payable, String msgId, PoboEnrolmentService.PainDebtor onBehalf,
                                             String debtorIban, String debtorBic, String debtorCcy, Supplier supplier) {
        // The debtor's real name: the treasury centre on behalf, else the payable's owning entity, else its legal
        // entity record — never a placeholder.
        String debtorName = onBehalf != null ? onBehalf.name()
            : payable.getOwningEntityName() != null && !payable.getOwningEntityName().isBlank()
            ? payable.getOwningEntityName()
            : Optional.ofNullable(payable.getOwningEntityId()).flatMap(legalEntityRepository::findById)
                .map(LegalEntity::getEntityName).filter(n -> !n.isBlank())
                .orElseThrow(() -> new BusinessException("Not available: pain.001 for payable "
                    + payable.getPayableNumber() + " — no owning entity name is recorded for the debtor"));
        LocalDateTime now = LocalDateTime.now();
        String creationDateTime = now.toString().replace("T", " ").substring(0, 19);

        StringBuilder xml = new StringBuilder();
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        xml.append("<Document xmlns=\"urn:iso:std:iso:20022:tech:xsd:pain.001.001.09\">\n");
        xml.append("  <CstmrCdtTrfInitn>\n");

        // Group Header (GrpHdr)
        xml.append("    <GrpHdr>\n");
        xml.append("      <MsgId>").append(msgId).append("</MsgId>\n");
        xml.append("      <CreDtTm>").append(creationDateTime).append("</CreDtTm>\n");
        xml.append("      <NbOfTxs>1</NbOfTxs>\n");
        xml.append("      <CtrlSum>").append(payable.getNetAmount().setScale(2, RoundingMode.HALF_UP)).append("</CtrlSum>\n");
        xml.append("      <InitgPty>\n");
        xml.append("        <Nm>").append(escapeXml(debtorName)).append("</Nm>\n");
        String initiatorCode = onBehalf != null ? onBehalf.code() : payable.getOwningEntityCode();
        if (initiatorCode != null) { // InitgPty/Id is optional: left out when no code is recorded
            xml.append("        <Id>\n");
            xml.append("          <OrgId>\n");
            xml.append("            <Othr>\n");
            xml.append("              <Id>").append(escapeXml(initiatorCode)).append("</Id>\n");
            xml.append("            </Othr>\n");
            xml.append("          </OrgId>\n");
            xml.append("        </Id>\n");
        }
        xml.append("      </InitgPty>\n");
        xml.append("    </GrpHdr>\n");

        // Payment Information (PmtInf)
        xml.append("    <PmtInf>\n");
        xml.append("      <PmtInfId>").append(payable.getPayableNumber()).append("</PmtInfId>\n");
        xml.append("      <PmtMtd>TRF</PmtMtd>\n"); // Transfer
        xml.append("      <BtchBookg>false</BtchBookg>\n");
        xml.append("      <NbOfTxs>1</NbOfTxs>\n");
        xml.append("      <CtrlSum>").append(payable.getNetAmount().setScale(2, RoundingMode.HALF_UP)).append("</CtrlSum>\n");

        // Payment Type Information
        xml.append("      <PmtTpInf>\n");
        xml.append("        <InstrPrty>").append(payable.getPaymentPriority() == PaymentPriority.HIGH ?
            "HIGH" : "NORM").append("</InstrPrty>\n");
        if ("EUR".equals(payable.getCurrencyCode())) { // SEPA is a euro scheme; other currencies name no service level
            xml.append("        <SvcLvl>\n");
            xml.append("          <Cd>SEPA</Cd>\n");
            xml.append("        </SvcLvl>\n");
        }
        xml.append("      </PmtTpInf>\n");

        // Requested Execution Date
        xml.append("      <ReqdExctnDt>\n");
        xml.append("        <Dt>").append(payable.getScheduledDate() != null ?
            payable.getScheduledDate() : LocalDate.now()).append("</Dt>\n");
        xml.append("      </ReqdExctnDt>\n");

        // Debtor (Payer)
        xml.append("      <Dbtr>\n");
        xml.append("        <Nm>").append(escapeXml(debtorName)).append("</Nm>\n");
        xml.append("      </Dbtr>\n");

        // Debtor Account: a real IBAN, resolved before the money moved
        xml.append("      <DbtrAcct>\n");
        xml.append("        <Id>\n");
        xml.append("          <IBAN>").append(escapeXml(debtorIban)).append("</IBAN>\n");
        xml.append("        </Id>\n");
        xml.append("        <Ccy>").append(debtorCcy != null ? debtorCcy : payable.getCurrencyCode()).append("</Ccy>\n");
        xml.append("      </DbtrAcct>\n");

        // Debtor Agent (Bank)
        xml.append("      <DbtrAgt>\n");
        xml.append("        <FinInstnId>\n");
        xml.append("          <BICFI>").append(escapeXml(debtorBic)).append("</BICFI>\n");
        xml.append("        </FinInstnId>\n");
        xml.append("      </DbtrAgt>\n");
        if (onBehalf != null) {
            xml.append("      <UltmtDbtr>\n");
            xml.append("        <Nm>").append(escapeXml(onBehalf.ultimateDebtor())).append("</Nm>\n");
            xml.append("      </UltmtDbtr>\n");
        }

        // Credit Transfer Transaction Information (CdtTrfTxInf)
        xml.append("      <CdtTrfTxInf>\n");

        // Payment ID
        xml.append("        <PmtId>\n");
        xml.append("          <InstrId>").append(payable.getPayableNumber()).append("-INSTR</InstrId>\n");
        xml.append("          <EndToEndId>").append(payable.getPayableNumber()).append("</EndToEndId>\n");
        xml.append("        </PmtId>\n");

        // Amount
        xml.append("        <Amt>\n");
        xml.append("          <InstdAmt Ccy=\"").append(payable.getCurrencyCode()).append("\">")
            .append(payable.getNetAmount().setScale(2, RoundingMode.HALF_UP)).append("</InstdAmt>\n");
        xml.append("        </Amt>\n");

        // Creditor Agent (the supplier's bank): its BIC, else its name; left out when neither is recorded
        if (supplier.bic() != null || supplier.bankName() != null) {
            xml.append("        <CdtrAgt>\n");
            xml.append("          <FinInstnId>\n");
            xml.append(supplier.bic() != null
                ? "            <BICFI>" + escapeXml(supplier.bic()) + "</BICFI>\n"
                : "            <Nm>" + escapeXml(supplier.bankName()) + "</Nm>\n");
            xml.append("          </FinInstnId>\n");
            xml.append("        </CdtrAgt>\n");
        }

        // Creditor (the supplier) and its bank account
        xml.append("        <Cdtr>\n");
        xml.append("          <Nm>").append(escapeXml(supplier.name())).append("</Nm>\n");
        xml.append("        </Cdtr>\n");
        xml.append("        <CdtrAcct>\n");
        xml.append("          <Id>\n");
        if (supplier.iban()) {
            xml.append("            <IBAN>").append(escapeXml(supplier.account())).append("</IBAN>\n");
        } else {
            xml.append("            <Othr>\n");
            xml.append("              <Id>").append(escapeXml(supplier.account())).append("</Id>\n");
            xml.append("            </Othr>\n");
        }
        xml.append("          </Id>\n");
        xml.append("        </CdtrAcct>\n");

        // Remittance Information
        xml.append("        <RmtInf>\n");
        xml.append("          <Ustrd>").append(escapeXml(
            payable.getInvoiceNumber() != null ? "Invoice: " + payable.getInvoiceNumber() :
            (payable.getDescription() != null ? payable.getDescription() : "Payment")
        )).append("</Ustrd>\n");
        xml.append("        </RmtInf>\n");

        xml.append("      </CdtTrfTxInf>\n");
        xml.append("    </PmtInf>\n");
        xml.append("  </CstmrCdtTrfInitn>\n");
        xml.append("</Document>");

        return xml.toString();
    }

    /**
     * Escape XML special characters.
     */
    private String escapeXml(String input) {
        if (input == null) return "";
        return input
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;");
    }

    // ========================================================================
    // PHASE 2: INTERCOMPANY OPERATIONS
    // ========================================================================

    /**
     * Create an intercompany payable.
     */
    @Transactional
    public IntercompanyPayableResponse createIntercompanyPayable(CreateIntercompanyPayableRequest request) {
        log.info("Creating IC payable: {} -> {}", 
            request.getOwningEntityCode(), request.getCounterpartyEntityCode());

        Payable payable = Payable.createIntercompanyPayable(
            request.getCorporateId(),
            request.getOwningEntityId(),
            request.getOwningEntityCode(),
            request.getOwningEntityName(),
            request.getCounterpartyEntityId(),
            request.getCounterpartyEntityCode(),
            request.getCounterpartyEntityName(),
            request.getPartyId(),
            request.getDescription(),
            request.getAmount(),
            request.getCurrencyCode()
        );

        payable.setDueDate(request.getDueDate());
        payable.setExternalReference(request.getExternalReference());
        payable.setPayableNumber(generatePayableNumber(request.getCorporateId()));
        payable.setCreatedBy(request.getCreatedBy());

        // Link to related receivable if provided
        if (request.getRelatedReceivableId() != null) {
            payable.setCounterpartyReceivableId(request.getRelatedReceivableId());
        }

        Payable saved = payableRepository.save(payable);
        log.info("Created IC payable: {}", saved.getPayableNumber());

        return mapToIcResponse(saved);
    }

    /**
     * Get intercompany payables for an entity.
     */
    @Transactional(readOnly = true)
    public List<IntercompanyPayableResponse> getIntercompanyPayablesByEntity(UUID owningEntityId) {
        List<Payable> payables = payableRepository.findByOwningEntityIdAndIsIntercompanyTrue(owningEntityId);
        return payables.stream().map(this::mapToIcResponse).collect(Collectors.toList());
    }

    /**
     * Get intercompany position between two entities.
     */
    @Transactional(readOnly = true)
    public IntercompanyPositionResponse getIntercompanyPosition(UUID entityId, UUID counterpartyId) {
        BigDecimal payablesTotal = payableRepository.sumIntercompanyExposure(entityId, counterpartyId);
        BigDecimal receivablesTotal = receivableRepository.sumIntercompanyOutstandingBetweenEntities(entityId, counterpartyId);

        // The sums are raw amounts; netting them is only meaningful in one currency.
        Set<String> currencies = new TreeSet<>();
        payableRepository.findIntercompanyExposureCurrencies(entityId, counterpartyId).stream()
            .filter(Objects::nonNull).forEach(currencies::add);
        receivableRepository.findIntercompanyOutstandingCurrenciesBetweenEntities(entityId, counterpartyId).stream()
            .filter(Objects::nonNull).forEach(currencies::add);
        if (currencies.size() > 1) {
            throw new BusinessException("Not available: intercompany position spans currencies " + currencies);
        }

        return IntercompanyPositionResponse.builder()
            .entityId(entityId)
            .counterpartyEntityId(counterpartyId)
            .payablesTotal(payablesTotal)
            .receivablesTotal(receivablesTotal)
            .netPosition(payablesTotal.subtract(receivablesTotal))
            .currencyCode(currencies.isEmpty() ? null : currencies.iterator().next())
            .build();
    }

    // ========================================================================
    // PHASE 2: NETTING INTEGRATION
    // ========================================================================

    /**
     * Get payables eligible for netting.
     */
    @Transactional(readOnly = true)
    public NettingEligiblePayablesResponse getNettingEligiblePayables(UUID owningEntityId) {
        List<Payable> payables;
        if (owningEntityId != null) {
            payables = payableRepository.findNettingEligibleByOwningEntity(owningEntityId);
        } else {
            payables = payableRepository.findNettingEligibleNotInCycle();
        }

        String reportingCcy = marketProfile.getDefaultCurrency();
        BigDecimal totalAmount = payables.stream()
            .map(p -> inCurrency(p.getNetAmount(), p, reportingCcy))
            .reduce(BigDecimal.ZERO, BigDecimal::add);

        // Group by owning entity
        java.util.Map<String, BigDecimal> byOwningEntity = payables.stream()
            .collect(Collectors.groupingBy(
                p -> p.getOwningEntityCode() != null ? p.getOwningEntityCode() : "UNKNOWN",
                Collectors.reducing(BigDecimal.ZERO, p -> inCurrency(p.getNetAmount(), p, reportingCcy), BigDecimal::add)
            ));

        // Group by counterparty
        java.util.Map<String, BigDecimal> byCounterparty = payables.stream()
            .filter(p -> p.getCounterpartyEntityCode() != null)
            .collect(Collectors.groupingBy(
                Payable::getCounterpartyEntityCode,
                Collectors.reducing(BigDecimal.ZERO, p -> inCurrency(p.getNetAmount(), p, reportingCcy), BigDecimal::add)
            ));

        return NettingEligiblePayablesResponse.builder()
            .payables(payables.stream().map(this::mapToResponse).collect(Collectors.toList()))
            .totalAmount(totalAmount)
            .currencyCode(reportingCcy)
            .count(payables.size())
            .byOwningEntity(byOwningEntity)
            .byCounterparty(byCounterparty)
            .build();
    }

    /**
     * Add payables to a netting cycle.
     */
    @Transactional
    public AddToNettingResponse addToNettingCycle(AddToNettingRequest request) {
        log.info("Adding {} payables to netting cycle: {}", 
            request.getPayableIds().size(), request.getNettingCycleId());

        List<NettingAddResult> results = new ArrayList<>();
        int successCount = 0;
        int failedCount = 0;
        BigDecimal totalAdded = BigDecimal.ZERO;

        for (UUID payableId : request.getPayableIds()) {
            try {
                Payable payable = payableRepository.findById(payableId)
                    .orElseThrow(() -> new RuntimeException("Payable not found"));
                // Only an approved bill is owed; a draft or one awaiting approval cannot be netted.
                if (payable.getStatus() != PayableStatus.APPROVED) {
                    throw new BusinessException(payable.getPayableNumber() + " is " + payable.getStatus()
                        + "; only approved payables can be netted");
                }

                NettingEntry entry = nettingService.addPayableToCycle(request.getNettingCycleId(), payable);

                results.add(NettingAddResult.builder()
                    .payableId(payableId)
                    .payableNumber(payable.getPayableNumber())
                    .nettingEntryId(entry.getId())
                    .success(true)
                    .build());

                successCount++;
                totalAdded = totalAdded.add(payable.getNetAmount());

            } catch (Exception e) {
                log.error("Failed to add payable to netting: {}", payableId, e);
                results.add(NettingAddResult.builder()
                    .payableId(payableId)
                    .success(false)
                    .errorMessage(e.getMessage())
                    .build());
                failedCount++;
            }
        }

        return AddToNettingResponse.builder()
            .nettingCycleId(request.getNettingCycleId())
            .nettingCycleRef("NET-" + request.getNettingCycleId().toString().substring(0, 8))
            .results(results)
            .successCount(successCount)
            .failedCount(failedCount)
            .totalAmountAdded(totalAdded)
            .build();
    }

    @Transactional(readOnly = true)
    public PayableListResponse getPayablesInNettingCycle(UUID nettingCycleId, int page, int size) {
        return mapToListResponse(payableRepository.findAllByNettingCycleId(nettingCycleId, PageRequest.of(page, size)));
    }

    /**
     * Remove payables from netting cycle.
     */
    @Transactional
    public int removeFromNettingCycle(UUID nettingCycleId) {
        return payableRepository.removeFromNettingCycle(nettingCycleId);
    }

    // ========================================================================
    // APPROVAL WORKFLOW
    // ========================================================================

    /**
     * Submit a draft payable for approval.
     */
    @Transactional
    public PayableResponse submitForApproval(UUID payableId, String submittedBy) {
        log.info("Submitting payable {} for approval by {}", payableId, submittedBy);

        Payable payable = payableRepository.findById(payableId)
            .orElseThrow(() -> new RuntimeException("Payable not found: " + payableId));

        if (payable.getStatus() != PayableStatus.DRAFT) {
            throw new RuntimeException("Only draft payables can be submitted for approval. Current status: " + payable.getStatus());
        }
        requireSubmittable(payable);

        payable.setStatus(PayableStatus.PENDING_APPROVAL);
        payable.setUpdatedBy(submittedBy);
        payable.setUpdatedAt(LocalDateTime.now());

        Payable saved = payableRepository.save(payable);
        log.info("Payable {} submitted for approval", saved.getPayableNumber());

        return mapToResponse(saved);
    }

    /**
     * Approve a pending payable.
     */
    @Transactional
    public PayableResponse approvePayable(UUID payableId, String approvedBy, String notes) {
        log.info("Approving payable {} by {}", payableId, approvedBy);

        Payable payable = payableRepository.findById(payableId)
            .orElseThrow(() -> new RuntimeException("Payable not found: " + payableId));

        if (payable.getStatus() != PayableStatus.PENDING_APPROVAL) {
            throw new RuntimeException("Only pending payables can be approved. Current status: " + payable.getStatus());
        }

        payable.setStatus(PayableStatus.APPROVED);
        payable.setApprovedBy(approvedBy);
        payable.setApprovedAt(LocalDateTime.now());
        if (notes != null && !notes.isEmpty()) {
            // Added to, not written over: the notes field also holds the creator's internal notes.
            payable.setNotes(payable.getNotes() == null || payable.getNotes().isBlank() ? notes : payable.getNotes() + "\n" + notes);
        }
        payable.setUpdatedBy(approvedBy);
        payable.setUpdatedAt(LocalDateTime.now());

        Payable saved = payableRepository.save(payable);
        log.info("Payable {} approved by {}", saved.getPayableNumber(), approvedBy);

        return mapToResponse(saved);
    }

    /**
     * Reject a pending payable.
     */
    @Transactional
    public PayableResponse rejectPayable(UUID payableId, String rejectedBy, String rejectionReason) {
        log.info("Rejecting payable {} by {} - reason: {}", payableId, rejectedBy, rejectionReason);

        Payable payable = payableRepository.findById(payableId)
            .orElseThrow(() -> new RuntimeException("Payable not found: " + payableId));

        if (payable.getStatus() != PayableStatus.PENDING_APPROVAL) {
            throw new RuntimeException("Only pending payables can be rejected. Current status: " + payable.getStatus());
        }

        payable.setStatus(PayableStatus.REJECTED);
        payable.setRejectionReason(rejectionReason);
        payable.setUpdatedBy(rejectedBy);
        payable.setUpdatedAt(LocalDateTime.now());

        Payable saved = payableRepository.save(payable);
        log.info("Payable {} rejected by {}", saved.getPayableNumber(), rejectedBy);

        return mapToResponse(saved);
    }

    /**
     * Schedule a payment for an approved payable.
     */
    @Transactional
    public PayableResponse schedulePayment(UUID payableId, LocalDate scheduledDate, String paymentPriority, String paymentMethod, String scheduledBy) {
        log.info("Scheduling payment for payable {} on {} by {}", payableId, scheduledDate, scheduledBy);

        Payable payable = payableRepository.findById(payableId)
            .orElseThrow(() -> new RuntimeException("Payable not found: " + payableId));

        if (payable.getStatus() != PayableStatus.APPROVED) {
            throw new RuntimeException("Only approved payables can be scheduled. Current status: " + payable.getStatus());
        }

        payable.setStatus(PayableStatus.SCHEDULED);
        payable.setScheduledDate(scheduledDate);
        if (paymentPriority != null) {
            payable.setPaymentPriority(PaymentPriority.valueOf(paymentPriority));
        }
        if (paymentMethod != null) {
            payable.setPaymentMethod(PaymentMethod.valueOf(paymentMethod));
        }
        payable.setUpdatedBy(scheduledBy);
        payable.setUpdatedAt(LocalDateTime.now());

        Payable saved = payableRepository.save(payable);
        log.info("Payable {} scheduled for payment on {}", saved.getPayableNumber(), scheduledDate);

        return mapToResponse(saved);
    }

    /**
     * Record a manual/external payment against a payable. Reuses {@link Payable#recordPayment}
     * (the same entity method {@link #executePayment} already applies for POBO/direct execution) so
     * paidAmount/outstandingAmount/status stay consistent between the two paths.
     */
    @Transactional
    public PayableResponse recordPayment(UUID payableId, RecordPaymentRequest request) {
        log.info("Recording payment of {} for payable {} by {}",
                request.getAmount(), payableId, request.getRecordedBy());

        Payable payable = payableRepository.findById(payableId)
            .orElseThrow(() -> new RuntimeException("Payable not found: " + payableId));

        if (payable.getStatus() != PayableStatus.APPROVED
                && payable.getStatus() != PayableStatus.SCHEDULED
                && payable.getStatus() != PayableStatus.PARTIAL) {
            throw new RuntimeException(
                "Only approved, scheduled, or partially-paid payables can record a payment. Current status: "
                    + payable.getStatus());
        }

        payable.recordPayment(request.getAmount());
        if (request.getPaymentReference() != null) {
            String note = "Payment " + request.getPaymentReference()
                + (request.getNotes() != null ? " - " + request.getNotes() : "");
            payable.setNotes(payable.getNotes() != null ? payable.getNotes() + "\n" + note : note);
        }
        payable.setUpdatedBy(request.getRecordedBy());
        payable.setUpdatedAt(LocalDateTime.now());

        Payable saved = payableRepository.save(payable);
        log.info("Payable {} recorded payment, new status {}", saved.getPayableNumber(), saved.getStatus());

        return mapToResponse(saved);
    }

    // ========================================================================
    // STATISTICS
    // ========================================================================

    @Transactional(readOnly = true)
    public PayableStatsResponse getStats(UUID corporateId) {
        // This would use the repository stats methods
        // Simplified implementation
        List<Payable> payables = payableRepository.findByCorporateIdOrderByCreatedAtDesc(corporateId);

        long totalCount = payables.size();
        long pendingCount = payables.stream().filter(p -> 
            p.getStatus() == PayableStatus.PENDING_APPROVAL || 
            p.getStatus() == PayableStatus.PENDING_POBO).count();
        long approvedCount = payables.stream().filter(p -> 
            p.getStatus() == PayableStatus.APPROVED || 
            p.getStatus() == PayableStatus.POBO_APPROVED).count();
        long paidCount = payables.stream().filter(p -> 
            p.getStatus() == PayableStatus.PAID || 
            p.getStatus() == PayableStatus.NETTED).count();
        long overdueCount = payables.stream().filter(Payable::isOverdue).count();
        long intercompanyCount = payables.stream().filter(p -> 
            Boolean.TRUE.equals(p.getIsIntercompany())).count();
        long poboCount = payables.stream().filter(p -> 
            p.getPaymentRoute() == PaymentRoute.POBO).count();

        // Totals in the market's currency, each payable converted at the stored rate (FX_RATE_UNAVAILABLE if none).
        String reportingCcy = marketProfile.getDefaultCurrency();
        BigDecimal totalAmount = payables.stream()
            .map(p -> inCurrency(p.getNetAmount(), p, reportingCcy))
            .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal outstandingAmount = payables.stream()
            .filter(p -> p.getStatus() != PayableStatus.PAID &&
                        p.getStatus() != PayableStatus.CANCELLED &&
                        p.getStatus() != PayableStatus.NETTED)
            .map(p -> inCurrency(p.getOutstandingAmount(), p, reportingCcy))
            .reduce(BigDecimal.ZERO, BigDecimal::add);

        return PayableStatsResponse.builder()
            .totalCount(totalCount)
            .pendingCount(pendingCount)
            .approvedCount(approvedCount)
            .paidCount(paidCount)
            .overdueCount(overdueCount)
            .intercompanyCount(intercompanyCount)
            .poboRequestedCount(poboCount)
            .totalAmount(totalAmount)
            .outstandingAmount(outstandingAmount)
            .currencyCode(reportingCcy)
            .build();
    }

    // ========================================================================
    // HELPER METHODS
    // ========================================================================

    /** A payable amount in {@code ccy} at the stored FX rate; never added across currencies unconverted. */
    private BigDecimal inCurrency(BigDecimal amount, Payable p, String ccy) {
        if (amount == null) return BigDecimal.ZERO;
        if (p.getCurrencyCode() == null) {
            throw new BusinessException("Not available: payable " + p.getPayableNumber() + " has no currency");
        }
        return fxRateService.convert(amount, p.getCurrencyCode(), ccy);
    }

    /**
     * The amount owed. The gross amount is VAT-inclusive (what the vendor's invoice totals), so
     * taxAmount is the VAT share already inside it, recorded for reporting -- adding it again
     * would bill the VAT twice.
     */
    static BigDecimal netOf(Payable p) {
        return nz(p.getGrossAmount())
            .subtract(nz(p.getDiscountAmount()))
            .subtract(nz(p.getWithholdingTax()));
    }

    private static BigDecimal nz(BigDecimal v) {
        return v != null ? v : BigDecimal.ZERO;
    }

    /** A payable is created or edited as a draft or as submitted for approval; never past that. */
    private static PayableStatus requestedStatus(String status, PayableStatus otherwise) {
        if (status == null) return otherwise;
        PayableStatus s = PayableStatus.valueOf(status);
        if (s != PayableStatus.DRAFT && s != PayableStatus.PENDING_APPROVAL) {
            throw new BusinessException("A payable can be saved as DRAFT or PENDING_APPROVAL, not " + s);
        }
        return s;
    }

    /** Pay Now refused because the rate must be negotiated (ihb-fx D7); the payable's Awaiting FX flag commits with it. */
    public static class NeedsNegotiatedRate extends BusinessException {
        public NeedsNegotiatedRate(String message) {
            super("FX_PAYMENT_AWAITING_FX", message);
        }
    }

    /**
     * Hands an approved cross-currency POBO payable to treasury's Awaiting FX list without trying to pay it (ihb-fx D7):
     * a file run whose FX, planned over the whole file, is above the live-price limit. Paid from the POBO tab.
     */
    @Transactional
    public void flagAwaitingFx(UUID payableId, String reason) {
        Payable p = payableRepository.findById(payableId)
            .orElseThrow(() -> new ResourceNotFoundException("Payable not found: " + payableId));
        p.setFxStatus(Payable.AWAITING_FX);
        p.setFxStatusReason(reason);
        payableRepository.save(p);
    }

    /** A payable waiting for treasury to negotiate its rate, with what the quote is asked for (T's entity and account). */
    public record AwaitingFxPayable(UUID payableId, String payableNumber, String invoiceNumber, String vendorName,
                                    String subsidiaryCode, String subsidiaryName, BigDecimal amount, String currencyCode,
                                    String reason, UUID payerEntityId, String payerCode, UUID paymentVaId,
                                    String paymentVaNumber, String settleCurrency, LocalDateTime flaggedAt) {
    }

    /**
     * The corporate's approved payables flagged Awaiting FX (ihb-fx D7), oldest first. Treasury asks for a firm quote
     * (for payment, on the payer's entity, buying the payable currency against {@code settleCurrency}) and pays with it.
     * The route is null-safe: a payable whose enrolment ended or broke is listed without payer, so it cannot be quoted.
     * ponytail: the quote is for the whole payable (T's deals that fit part of it are left for others); the flag is
     * cleared by a payment, by the payable leaving a payable status (Payable#dropStaleFxStatus) and by the enrolment
     * ending, so one that merely stops needing a quote (T booked a deal) stays listed until it is paid.
     */
    @Transactional(readOnly = true)
    public List<AwaitingFxPayable> awaitingFx(UUID corporateId) {
        LocalDate today = LocalDate.now();
        return payableRepository.findByCorporateIdAndFxStatus(corporateId, Payable.AWAITING_FX).stream()
            .filter(Payable::canBePaid)
            .sorted(Comparator.comparing(Payable::getUpdatedAt, Comparator.nullsLast(Comparator.naturalOrder())))
            .map(p -> {
                PoboEnrolmentService.Route r;
                try {
                    r = poboRoute(p, today);
                } catch (BusinessException e) {
                    r = null;
                }
                return new AwaitingFxPayable(p.getId(), p.getPayableNumber(), p.getInvoiceNumber(), p.getVendorName(),
                    p.getOwningEntityCode(), p.getOwningEntityName(), p.getNetAmount(), p.getCurrencyCode(), p.getFxStatusReason(),
                    r == null ? null : r.payer().getId(), r == null ? null : r.payer().getEntityCode(),
                    r == null ? null : r.paymentVa().getId(), r == null ? null : r.paymentVa().getVaNumber(),
                    r == null ? null : r.paymentVa().getCurrencyCode(), p.getUpdatedAt());
            }).toList();
    }

    /** The POBO route for {@code p} on {@code day}: its owner's active enrolment for its currency, unless the payable
     * is intercompany or opted out (spec R4-R6, D4). */
    private PoboEnrolmentService.Route poboRoute(Payable p, LocalDate day) {
        if (Boolean.TRUE.equals(p.getIsIntercompany()) || Boolean.TRUE.equals(p.getPayDirectly())) return null;
        return poboEnrolments.route(p.getOwningEntityId(), p.getCurrencyCode(), day).orElse(null);
    }

    /** Why {@code p} is paid directly although its owner is enrolled for POBO (D4/D5), or null. */
    private String directReason(Payable p, LocalDate day) {
        if (Boolean.TRUE.equals(p.getIsIntercompany())) return null;
        if (Boolean.TRUE.equals(p.getPayDirectly())) {
            return poboEnrolments.route(p.getOwningEntityId(), p.getCurrencyCode(), day)
                .map(r -> "Paid directly instead of through " + r.payer().getEntityCode() + " (chosen on the payable)")
                .orElse(null);
        }
        return poboEnrolments.notEnrolledReason(p.getOwningEntityId(), p.getCurrencyCode(), day);
    }

    /**
     * Sets the payable's POBO fields from its owner's enrolment on {@code day} (spec R4-R7): POBO -> paid by the
     * enrolment's treasury centre, booked to (and sourced from) the owner's IHB current account; otherwise direct, with
     * the reason when the owner is enrolled elsewhere or opted out. Run at create, edit and payment: the enrolment on the
     * payment date decides. Intercompany / netting routes are left alone.
     */
    private PoboEnrolmentService.Route applyPoboRoute(Payable p, LocalDate day) {
        PoboEnrolmentService.Route route = poboRoute(p, day);
        if (route == null && p.getBehalfOfVaId() != null && p.getBehalfOfVaId().equals(p.getVirtualAccountId())) {
            p.setVirtualAccountId(null); // the IHB current account came from the enrolment; direct pays from the owner's own
        }
        p.setIsPobo(route != null);
        p.setPaymentViaEntityId(route != null ? route.payer().getId() : null);
        p.setPaymentViaEntityCode(route != null ? route.payer().getEntityCode() : null);
        p.setBehalfOfEntity(route != null ? route.subsidiary().getEntityName() : null);
        p.setBehalfOfVaId(route != null ? route.ihbCurrent().getId() : null);
        if (route != null) p.setVirtualAccountId(route.ihbCurrent().getId());
        if (p.getPaymentRoute() == null || p.getPaymentRoute() == PaymentRoute.DIRECT || p.getPaymentRoute() == PaymentRoute.POBO) {
            p.setPaymentRoute(route != null ? PaymentRoute.POBO : PaymentRoute.DIRECT);
        }
        p.setPaymentRouteNote(route != null ? null : directReason(p, day));
        return route;
    }

    /** What an approver needs before a payable can go for approval. Drafts may be incomplete. */
    private static void requireSubmittable(Payable p) {
        List<String> missing = new ArrayList<>();
        if (p.getInvoiceNumber() == null || p.getInvoiceNumber().isBlank()) missing.add("invoice number");
        if (p.getGrossAmount() == null || p.getGrossAmount().signum() <= 0) missing.add("an amount above zero");
        if (p.getDueDate() == null) missing.add("due date");
        if (p.getPartyId() == null && p.getVendorName() == null) missing.add("vendor");
        if (p.getVirtualAccountId() == null) missing.add("source account");
        if (!missing.isEmpty()) {
            throw new BusinessException("Cannot submit for approval: needs " + String.join(", ", missing));
        }
    }

    private String generatePayableNumber(UUID corporateId) {
        return "PAY-" + System.currentTimeMillis() + "-" + 
            corporateId.toString().substring(0, 4).toUpperCase();
    }

    private void enrichFromParty(Payable payable, UUID partyId) {
        partyRepository.findById(partyId).ifPresent(party -> {
            if (payable.getVendorName() == null) {
                payable.setVendorName(party.getLegalName());
            }
            payable.setVendorId(party.getId());
            
            // Set netting eligibility from party
            if (party.canParticipateInNetting()) {
                payable.setNettingEligible(true);
            }
            
            // Set intercompany from party
            if (party.isGroupEntity()) {
                payable.setIsIntercompany(true);
                payable.setCounterpartyEntityId(party.getLinkedLegalEntityId());
                payable.setCounterpartyEntityCode(party.getLinkedLegalEntityCode());
                payable.setNettingEligible(true);
                payable.setPaymentRoute(PaymentRoute.INTERCOMPANY);
            }
        });
    }

    private PayableResponse mapToResponse(Payable p) {
        return PayableResponse.builder()
            .id(p.getId())
            .payableNumber(p.getPayableNumber())
            .externalReference(p.getExternalReference())
            .invoiceNumber(p.getInvoiceNumber())
            .payableType(p.getPayableType() != null ? p.getPayableType().name() : null)
            .corporateId(p.getCorporateId())
            .programId(p.getProgramId())
            .virtualAccountId(p.getVirtualAccountId())
            // Entity context
            .owningEntityId(p.getOwningEntityId())
            .owningEntityCode(p.getOwningEntityCode())
            .owningEntityName(p.getOwningEntityName())
            // Party
            .partyId(p.getPartyId())
            .partyBankAccountId(p.getPartyBankAccountId())
            // Vendor
            .vendorId(p.getVendorId())
            .vendorName(p.getVendorName())
            .vendorAccount(p.getVendorAccount())
            .vendorBank(p.getVendorBank())
            // Amounts
            .currencyCode(p.getCurrencyCode())
            .grossAmount(p.getGrossAmount())
            .discountAmount(p.getDiscountAmount())
            .taxAmount(p.getTaxAmount())
            .withholdingTax(p.getWithholdingTax())
            .netAmount(p.getNetAmount())
            .paidAmount(p.getPaidAmount())
            .outstandingAmount(p.getOutstandingAmount())
            // Dates
            .invoiceDate(p.getInvoiceDate())
            .receivedDate(p.getReceivedDate())
            .dueDate(p.getDueDate())
            .paymentTermsDays(p.getPaymentTermsDays())
            .daysUntilDue(p.getDaysUntilDue())
            .agingBucket(p.getAgingBucket())
            // Status
            .status(p.getStatus() != null ? p.getStatus().name() : null)
            .paymentStatus(p.getPaymentStatus() != null ? p.getPaymentStatus().name() : null)
            .isOverdue(p.isOverdue())
            // Payment route
            .paymentRoute(p.getPaymentRoute() != null ? p.getPaymentRoute().name() : null)
            .paymentViaEntityId(p.getPaymentViaEntityId())
            .paymentViaEntityCode(p.getPaymentViaEntityCode())
            .paymentRouteDescription(p.getPaymentRouteDescription())
            // POBO
            .poboRequestId(p.getPoboRequestId())
            .poboRequestStatus(p.getPoboRequestStatus() != null ? p.getPoboRequestStatus().name() : null)
            .poboTransactionRef(p.getPoboTransactionRef())
            .fxStatus(p.getFxStatus())
            .fxStatusReason(p.getFxStatusReason())
            .poboRechargeId(p.getPoboRechargeId())
            .poboRequestedAt(p.getPoboRequestedAt())
            .poboRequestedBy(p.getPoboRequestedBy())
            .poboActionedAt(p.getPoboActionedAt())
            .poboActionedBy(p.getPoboActionedBy())
            // Intercompany
            .isIntercompany(p.getIsIntercompany())
            .counterpartyEntityId(p.getCounterpartyEntityId())
            .counterpartyEntityCode(p.getCounterpartyEntityCode())
            .counterpartyEntityName(p.getCounterpartyEntityName())
            .counterpartyReceivableId(p.getCounterpartyReceivableId())
            // Netting
            .nettingEligible(p.getNettingEligible())
            .nettingCycleId(p.getNettingCycleId())
            .nettingCycleRef(p.getNettingCycleRef())
            .nettingEntryId(p.getNettingEntryId())
            .nettingStatus(p.getNettingStatus() != null ? p.getNettingStatus().name() : null)
            .nettingSettlementRef(p.getNettingSettlementRef())
            .nettingSettledAt(p.getNettingSettledAt())
            // Approval
            .approvalRequired(p.getApprovalRequired())
            .approvalLevel(p.getApprovalLevel())
            .approvedBy(p.getApprovedBy())
            .approvedAt(p.getApprovedAt())
            .rejectionReason(p.getRejectionReason())
            // Scheduling
            .scheduledDate(p.getScheduledDate())
            .paymentPriority(p.getPaymentPriority() != null ? p.getPaymentPriority().name() : null)
            .paymentMethod(p.getPaymentMethod() != null ? p.getPaymentMethod().name() : null)
            .paymentChannel(p.getPaymentChannel() != null ? p.getPaymentChannel().name() : null)
            .paymentBatchId(p.getPaymentBatchId())
            // Hierarchy
            .hierarchyNodeId(p.getHierarchyNodeId())
            .hierarchyPath(p.getHierarchyPath())
            // Metadata
            .description(p.getDescription())
            .notes(p.getNotes())
            .vendorReference(p.getVendorReference())
            .isPobo(p.getIsPobo())
            .payDirectly(p.getPayDirectly())
            .paymentRouteNote(p.getPaymentRouteNote())
            .behalfOfVaId(p.getBehalfOfVaId())
            .hasInvoiceDocument(p.getHasInvoiceDocument())
            .documentCount(p.getDocumentCount())
            // Audit
            .createdBy(p.getCreatedBy())
            .createdAt(p.getCreatedAt())
            .updatedBy(p.getUpdatedBy())
            .updatedAt(p.getUpdatedAt())
            // Computed flags. canBePaid also requires a source VA and a supplier account -- the status check alone
            // (Payable.canBePaid()) isn't enough to actually execute a payment; see
            // PayablesService.executePayment()'s own guards (source VA, supplier(...)) for the same requirements.
            .canBePaid(p.canBePaid() && p.getVirtualAccountId() != null && p.hasSupplierAccount())
            .canAddToNetting(p.canAddToNetting())
            .build();
    }

    private IntercompanyPayableResponse mapToIcResponse(Payable p) {
        return IntercompanyPayableResponse.builder()
            .id(p.getId())
            .payableNumber(p.getPayableNumber())
            .owningEntityId(p.getOwningEntityId())
            .owningEntityCode(p.getOwningEntityCode())
            .owningEntityName(p.getOwningEntityName())
            .counterpartyEntityId(p.getCounterpartyEntityId())
            .counterpartyEntityCode(p.getCounterpartyEntityCode())
            .counterpartyEntityName(p.getCounterpartyEntityName())
            .amount(p.getNetAmount())
            .currencyCode(p.getCurrencyCode())
            .dueDate(p.getDueDate())
            .status(p.getStatus() != null ? p.getStatus().name() : null)
            .description(p.getDescription())
            .counterpartyReceivableId(p.getCounterpartyReceivableId())
            .nettingStatus(p.getNettingStatus() != null ? p.getNettingStatus().name() : null)
            .nettingCycleId(p.getNettingCycleId())
            .nettingCycleRef(p.getNettingCycleRef())
            .createdAt(p.getCreatedAt())
            .build();
    }

    private PayableListResponse mapToListResponse(Page<Payable> page) {
        return PayableListResponse.builder()
            .payables(page.getContent().stream().map(this::mapToResponse).collect(Collectors.toList()))
            .page(page.getNumber())
            .size(page.getSize())
            .totalElements(page.getTotalElements())
            .totalPages(page.getTotalPages())
            .hasNext(page.hasNext())
            .hasPrevious(page.hasPrevious())
            .build();
    }
}