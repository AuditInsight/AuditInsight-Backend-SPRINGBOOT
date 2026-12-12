package com.diana.auditinsightbackendspringboot.Services;

import com.diana.auditinsightbackendspringboot.DTOs.RequestMeta;
import com.diana.auditinsightbackendspringboot.DTOs.SignEvidenceRequest;
import com.diana.auditinsightbackendspringboot.DTOs.SignatureResponse;
import com.diana.auditinsightbackendspringboot.Enum.AccessBasis;
import com.diana.auditinsightbackendspringboot.Enum.SignatureRequestStatus;
import com.diana.auditinsightbackendspringboot.Exceptions.Custom.InvalidRecord;
import com.diana.auditinsightbackendspringboot.Models.Evidence;
import com.diana.auditinsightbackendspringboot.Models.EvidenceSignature;
import com.diana.auditinsightbackendspringboot.Models.Organisation;
import com.diana.auditinsightbackendspringboot.Models.SignatureRequest;
import com.diana.auditinsightbackendspringboot.Repositories.EvidenceRepository;
import com.diana.auditinsightbackendspringboot.Repositories.EvidenceSignatureRepository;
import com.diana.auditinsightbackendspringboot.Repositories.OrganisationRepository;
import com.diana.auditinsightbackendspringboot.Repositories.SignatureRequestRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class GuestSigningServiceTest {

    @Mock private SignatureRequestRepository requestRepo;
    @Mock private EvidenceRepository evidenceRepo;
    @Mock private EvidenceSignatureRepository signatureRepo;
    @Mock private OrganisationRepository orgRepo;
    @Mock private EntitlementService entitlementService;
    @Mock private SignatureService signatureService;
    @Mock private SigningVerificationService verification;
    @Mock private SignedVersionService signedVersionService;
    @Mock private SigningModeService signingMode;
    @Mock private AuditTrailService auditTrail;

    private GuestSigningService service;
    private final String token = GuestSigningTokens.newToken();
    private SignatureRequest request;
    private Evidence evidence;

    @BeforeEach
    void setUp() {
        service = new GuestSigningService(requestRepo, evidenceRepo, signatureRepo, orgRepo, entitlementService,
                signatureService, verification, signedVersionService, signingMode, auditTrail);
        evidence = new Evidence();
        evidence.setId(UUID.randomUUID());
        evidence.setOrganisationId(UUID.randomUUID());
        evidence.setDocumentName("Contract.pdf");
        evidence.setFileType("pdf");
        request = new SignatureRequest();
        request.setId(UUID.randomUUID());
        request.setEvidenceId(evidence.getId());
        request.setOrganisationId(evidence.getOrganisationId());
        request.setRequestedBy(1L);
        request.setRequestedByName("Diana");
        request.setRequestedUserName("Guest Person");
        request.setGuestEmail("guest@outside.org");
        request.setGuestTokenHash(GuestSigningTokens.hash(token));
        request.setStatus(SignatureRequestStatus.PENDING);
        request.setExpiresAt(LocalDateTime.now().plusDays(3));

        when(requestRepo.findByGuestTokenHash(GuestSigningTokens.hash(token))).thenReturn(Mono.just(request));
        when(evidenceRepo.findById(evidence.getId())).thenReturn(Mono.just(evidence));
        Organisation org = new Organisation();
        org.setName("ABC Ltd");
        when(orgRepo.findById(evidence.getOrganisationId())).thenReturn(Mono.just(org));
        when(signingMode.isPlaceable(evidence)).thenReturn(true);
        when(auditTrail.recordGuest(any(), any(), any(), any(), any(), any())).thenReturn(Mono.empty());
        access(true);
    }

    private void access(boolean has) {
        when(entitlementService.resolve(evidence.getOrganisationId())).thenReturn(Mono.just(
                new EntitlementService.Entitlement(has ? AccessBasis.PAID : AccessBasis.PAYMENT_REQUIRED,
                        null, null, null, null, null)));
    }

    private static void expectError(Mono<?> mono, String messagePart) {
        StepVerifier.create(mono)
                .expectErrorMatches(e -> e instanceof InvalidRecord && e.getMessage().contains(messagePart))
                .verify();
    }

    private SignEvidenceRequest typedSignature(String code) {
        SignEvidenceRequest body = new SignEvidenceRequest();
        body.setTypedName("Guest Person");
        body.setVerificationCode(code);
        return body;
    }

    @Test
    void view_pendingLinkShowsTheDocumentAndIsLogged() {
        StepVerifier.create(service.view(token, RequestMeta.NONE))
                .assertNext(v -> {
                    assertEquals("PENDING", v.state());
                    assertEquals("Contract.pdf", v.documentName());
                    assertEquals("ABC Ltd", v.organisationName());
                    assertEquals("Guest Person", v.guestName());
                })
                .verifyComplete();
        verify(auditTrail).recordGuest(eq(evidence), eq(com.diana.auditinsightbackendspringboot.Enum.AuditEventType.GUEST_LINK_OPENED),
                eq("Guest Person"), eq("guest@outside.org"), any(), any());
    }

    @Test
    void view_unknownOrMalformedTokensGetTheSameAnswer() {
        String other = GuestSigningTokens.newToken();
        when(requestRepo.findByGuestTokenHash(GuestSigningTokens.hash(other))).thenReturn(Mono.empty());
        expectError(service.view(other, RequestMeta.NONE), "not valid");
        expectError(service.view("../../etc/passwd", RequestMeta.NONE), "not valid");
    }

    @Test
    void view_expiredLink() {
        request.setExpiresAt(LocalDateTime.now().minusMinutes(1));
        StepVerifier.create(service.view(token, RequestMeta.NONE))
                .assertNext(v -> assertEquals("EXPIRED", v.state()))
                .verifyComplete();
    }

    @Test
    void view_organisationWithoutAccessIsUnavailable() {
        access(false);
        StepVerifier.create(service.view(token, RequestMeta.NONE))
                .assertNext(v -> assertEquals("UNAVAILABLE", v.state()))
                .verifyComplete();
    }

    @Test
    void sign_cancelledRequestIsRefused() {
        request.setStatus(SignatureRequestStatus.CANCELLED);
        expectError(service.sign(token, typedSignature("123456"), RequestMeta.NONE), "cancelled");
        verify(verification, never()).claimGuest(any(), any(), any());
    }

    @Test
    void sign_expiredLinkIsRefused() {
        request.setExpiresAt(LocalDateTime.now().minusDays(1));
        expectError(service.sign(token, typedSignature("123456"), RequestMeta.NONE), "expired");
    }

    @Test
    void sign_needsASignature() {
        SignEvidenceRequest body = new SignEvidenceRequest();
        body.setVerificationCode("123456");
        expectError(service.sign(token, body, RequestMeta.NONE), "Draw or type");
    }

    @Test
    void sign_refusedWhenOrganisationHasNoAccess() {
        access(false);
        expectError(service.sign(token, typedSignature("123456"), RequestMeta.NONE), "can't be signed right now");
    }

    @Test
    void sign_checksTheCodeThenSavesTheGuestSignature() {
        UUID codeId = UUID.randomUUID();
        when(signatureRepo.findGuestSignature(evidence.getId(), "guest@outside.org")).thenReturn(Mono.empty());
        when(verification.claimGuest(request.getId(), evidence.getId(), "123456")).thenReturn(Mono.just(codeId));
        SignatureResponse saved = new SignatureResponse();
        saved.setId(UUID.randomUUID());
        saved.setSignerName("Guest Person");
        when(signatureService.persistGuestSignature(eq(evidence), eq(request), isNull(), isNull(), eq("Guest Person"),
                isNull(), eq(List.of()), isNull(), any())).thenReturn(Mono.just(saved));

        StepVerifier.create(service.sign(token, typedSignature("123456"), RequestMeta.NONE))
                .expectNext(saved)
                .verifyComplete();
        verify(signedVersionService).createVersionAfterSigning(evidence, saved.getId(), null);
    }

    @Test
    void sign_givesTheCodeBackWhenSavingFails() {
        UUID codeId = UUID.randomUUID();
        when(signatureRepo.findGuestSignature(evidence.getId(), "guest@outside.org")).thenReturn(Mono.empty());
        when(verification.claimGuest(request.getId(), evidence.getId(), "123456")).thenReturn(Mono.just(codeId));
        when(verification.release(codeId)).thenReturn(Mono.empty());
        when(signatureService.persistGuestSignature(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Mono.error(new InvalidRecord("You have already signed this document")));

        expectError(service.sign(token, typedSignature("123456"), RequestMeta.NONE), "already signed");
        verify(verification).release(codeId);
    }

    @Test
    void sign_alreadySignedGuestIsRefused() {
        when(signatureRepo.findGuestSignature(evidence.getId(), "guest@outside.org"))
                .thenReturn(Mono.just(new EvidenceSignature()));
        expectError(service.sign(token, typedSignature("123456"), RequestMeta.NONE), "already signed");
        verify(verification, never()).claimGuest(any(), any(), anyString());
    }

    @Test
    void decline_marksTheRequestDeclined() {
        when(requestRepo.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        StepVerifier.create(service.decline(token, RequestMeta.NONE))
                .assertNext(v -> assertEquals("DECLINED", v.state()))
                .verifyComplete();
        assertEquals(SignatureRequestStatus.DECLINED, request.getStatus());
    }

    @Test
    void signedCopy_onlyAfterSigning() {
        expectError(service.signedCopy(token, RequestMeta.NONE), "after you sign");
    }
}
