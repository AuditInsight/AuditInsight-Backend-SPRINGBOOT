package com.diana.auditinsightbackendspringboot.Services;

import com.diana.auditinsightbackendspringboot.DTOs.GuestSignerRequest;
import com.diana.auditinsightbackendspringboot.DTOs.RequestMeta;
import com.diana.auditinsightbackendspringboot.DTOs.RequestSignatureRequest;
import com.diana.auditinsightbackendspringboot.Enum.MemberStatus;
import com.diana.auditinsightbackendspringboot.Enum.Role;
import com.diana.auditinsightbackendspringboot.Enum.SignatureRequestStatus;
import com.diana.auditinsightbackendspringboot.Exceptions.Custom.ForbiddenException;
import com.diana.auditinsightbackendspringboot.Exceptions.Custom.InvalidRecord;
import com.diana.auditinsightbackendspringboot.Models.Evidence;
import com.diana.auditinsightbackendspringboot.Models.Organisation;
import com.diana.auditinsightbackendspringboot.Models.OrganisationMember;
import com.diana.auditinsightbackendspringboot.Models.SignatureRequest;
import com.diana.auditinsightbackendspringboot.Models.User;
import com.diana.auditinsightbackendspringboot.Repositories.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Asking people outside the organisation to sign, and cancelling requests. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SignatureServiceGuestRequestTest {

    @Mock private EvidenceRepository evidenceRepo;
    @Mock private EvidenceSignatureRepository signatureRepo;
    @Mock private SignatureRequestRepository requestRepo;
    @Mock private OrganisationMemberRepository memberRepo;
    @Mock private UserRepository userRepo;
    @Mock private OrgAccessService orgAccessService;
    @Mock private EmailService emailService;
    @Mock private SignedVersionService signedVersionService;
    @Mock private EvidenceSignaturePlacementRepository placementRepo;
    @Mock private AuditTrailService auditTrail;
    @Mock private SigningModeService signingMode;
    @Mock private SigningVerificationService verification;
    @Mock private OrganisationRepository orgRepo;

    private SignatureService service;
    private Evidence evidence;
    private User requester;
    private OrganisationMember requesterMember;

    @BeforeEach
    void setUp() {
        service = new SignatureService(evidenceRepo, signatureRepo, requestRepo, memberRepo, userRepo, orgAccessService,
                emailService, signedVersionService, placementRepo, auditTrail, signingMode, verification, orgRepo);
        evidence = new Evidence();
        evidence.setId(UUID.randomUUID());
        evidence.setOrganisationId(UUID.randomUUID());
        evidence.setDocumentName("Contract.pdf");
        requester = new User();
        requester.setId(1L);
        requester.setUsername("member@company.com");
        requester.setFullName("Member One");
        requesterMember = new OrganisationMember();
        requesterMember.setRole(Role.MEMBER);
        requesterMember.setStatus(MemberStatus.ACTIVE);

        when(evidenceRepo.findById(evidence.getId())).thenReturn(Mono.just(evidence));
        when(orgAccessService.resolveGatedMember(evidence.getOrganisationId(), "member@company.com"))
                .thenReturn(Mono.just(new OrgAccessService.OrgMemberContext(requester, requesterMember)));
        when(orgAccessService.resolveActiveMember(evidence.getOrganisationId(), "member@company.com"))
                .thenReturn(Mono.just(new OrgAccessService.OrgMemberContext(requester, requesterMember)));
        when(auditTrail.record(any(), any(), any(), any(), any())).thenReturn(Mono.empty());
        when(requestRepo.save(any())).thenAnswer(inv -> {
            SignatureRequest r = inv.getArgument(0);
            if (r.getId() == null) r.setId(UUID.randomUUID());
            return Mono.just(r);
        });
        Organisation org = new Organisation();
        org.setName("ABC Ltd");
        when(orgRepo.findById(evidence.getOrganisationId())).thenReturn(Mono.just(org));
    }

    private RequestSignatureRequest guests(String... emails) {
        RequestSignatureRequest body = new RequestSignatureRequest();
        body.setGuests(java.util.Arrays.stream(emails).map(e -> {
            GuestSignerRequest g = new GuestSignerRequest();
            g.setEmail(e);
            g.setName("Outside Person");
            return g;
        }).toList());
        body.setMessage("Please sign");
        return body;
    }

    @Test
    void outsider_getsAGuestRequestWithAHashedLinkAndAnEmail() {
        when(userRepo.findByUsername("guest@outside.org")).thenReturn(Mono.empty());
        when(signatureRepo.findGuestSignature(evidence.getId(), "guest@outside.org")).thenReturn(Mono.empty());
        when(requestRepo.findPendingGuestRequest(evidence.getId(), "guest@outside.org")).thenReturn(Mono.empty());

        StepVerifier.create(service.requestSignatures("member@company.com", evidence.getId(),
                        guests("Guest@Outside.org "), RequestMeta.NONE))
                .assertNext(list -> {
                    assertEquals(1, list.size());
                    assertTrue(list.get(0).isGuest());
                    assertEquals("guest@outside.org", list.get(0).getGuestEmail());
                    assertNull(list.get(0).getRequestedUserId());
                })
                .verifyComplete();

        ArgumentCaptor<SignatureRequest> saved = ArgumentCaptor.forClass(SignatureRequest.class);
        verify(requestRepo).save(saved.capture());
        SignatureRequest r = saved.getValue();
        assertEquals(64, r.getGuestTokenHash().length());
        assertEquals(SignatureRequestStatus.PENDING, r.getStatus());
        assertTrue(r.getExpiresAt().isAfter(LocalDateTime.now().plusDays(13)));

        ArgumentCaptor<String> token = ArgumentCaptor.forClass(String.class);
        verify(emailService, timeout(2000)).sendGuestSignatureRequestEmail(eq("guest@outside.org"),
                eq("Outside Person"), eq("Member One"), eq("ABC Ltd"), eq("Contract.pdf"), eq("Please sign"),
                token.capture(), any());
        // The email carries the token; the database only has its hash.
        assertEquals(r.getGuestTokenHash(), GuestSigningTokens.hash(token.getValue()));
    }

    @Test
    void guestEmailOfAnActiveMember_becomesAMemberRequest() {
        User colleague = new User();
        colleague.setId(2L);
        colleague.setUsername("colleague@company.com");
        colleague.setFullName("Colleague");
        OrganisationMember m = new OrganisationMember();
        m.setStatus(MemberStatus.ACTIVE);
        when(userRepo.findByUsername("colleague@company.com")).thenReturn(Mono.just(colleague));
        when(userRepo.findById(2L)).thenReturn(Mono.just(colleague));
        when(memberRepo.findByOrganisationIdAndUserId(evidence.getOrganisationId(), 2L)).thenReturn(Mono.just(m));
        when(signatureRepo.findByEvidenceIdAndSignerId(evidence.getId(), 2L)).thenReturn(Mono.empty());
        when(requestRepo.findByEvidenceIdAndRequestedUserIdAndStatus(evidence.getId(), 2L, SignatureRequestStatus.PENDING))
                .thenReturn(Mono.empty());

        StepVerifier.create(service.requestSignatures("member@company.com", evidence.getId(),
                        guests("colleague@company.com"), RequestMeta.NONE))
                .assertNext(list -> {
                    assertEquals(1, list.size());
                    assertEquals(2L, list.get(0).getRequestedUserId());
                    assertTrue(!list.get(0).isGuest());
                })
                .verifyComplete();
        verify(emailService, never()).sendGuestSignatureRequestEmail(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void secondOpenRequestToTheSameGuest_isRefused() {
        when(userRepo.findByUsername("guest@outside.org")).thenReturn(Mono.empty());
        when(signatureRepo.findGuestSignature(evidence.getId(), "guest@outside.org")).thenReturn(Mono.empty());
        when(requestRepo.findPendingGuestRequest(evidence.getId(), "guest@outside.org"))
                .thenReturn(Mono.just(new SignatureRequest()));

        StepVerifier.create(service.requestSignatures("member@company.com", evidence.getId(),
                        guests("guest@outside.org"), RequestMeta.NONE))
                .expectErrorMatches(e -> e instanceof InvalidRecord && e.getMessage().contains("already been asked"))
                .verify();
    }

    @Test
    void emptyRequest_isRefused() {
        StepVerifier.create(service.requestSignatures("member@company.com", evidence.getId(),
                        new RequestSignatureRequest(), RequestMeta.NONE))
                .expectErrorMatches(e -> e instanceof InvalidRecord && e.getMessage().contains("outside the organisation"))
                .verify();
    }

    private SignatureRequest pendingGuestRequest(Long sentBy) {
        SignatureRequest r = new SignatureRequest();
        r.setId(UUID.randomUUID());
        r.setEvidenceId(evidence.getId());
        r.setOrganisationId(evidence.getOrganisationId());
        r.setRequestedBy(sentBy);
        r.setGuestEmail("guest@outside.org");
        r.setStatus(SignatureRequestStatus.PENDING);
        when(requestRepo.findById(r.getId())).thenReturn(Mono.just(r));
        return r;
    }

    @Test
    void cancel_bySender_withdrawsTheRequest() {
        SignatureRequest r = pendingGuestRequest(1L);
        StepVerifier.create(service.cancel("member@company.com", r.getId(), RequestMeta.NONE))
                .assertNext(res -> assertEquals(SignatureRequestStatus.CANCELLED, res.getStatus()))
                .verifyComplete();
        assertNotNull(r.getRespondedAt());
    }

    @Test
    void cancel_byAnotherMemberWhoIsNotOwner_isForbidden() {
        SignatureRequest r = pendingGuestRequest(99L);
        StepVerifier.create(service.cancel("member@company.com", r.getId(), RequestMeta.NONE))
                .expectError(ForbiddenException.class)
                .verify();
        verify(requestRepo, never()).save(any());
    }

    @Test
    void cancel_byOwner_isAllowedForAnyRequest() {
        requesterMember.setRole(Role.CLIENT);
        SignatureRequest r = pendingGuestRequest(99L);
        StepVerifier.create(service.cancel("member@company.com", r.getId(), RequestMeta.NONE))
                .assertNext(res -> assertEquals(SignatureRequestStatus.CANCELLED, res.getStatus()))
                .verifyComplete();
    }
}
