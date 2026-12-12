package com.diana.auditinsightbackendspringboot.Repositories;

import com.diana.auditinsightbackendspringboot.Enum.SignatureRequestStatus;
import com.diana.auditinsightbackendspringboot.Models.SignatureRequest;
import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.repository.reactive.ReactiveCrudRepository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

public interface SignatureRequestRepository extends ReactiveCrudRepository<SignatureRequest, UUID> {
    Flux<SignatureRequest> findAllByEvidenceIdAndStatus(UUID evidenceId, SignatureRequestStatus status);
    Flux<SignatureRequest> findAllByRequestedUserIdAndStatusOrderByCreatedAtDesc(Long requestedUserId, SignatureRequestStatus status);
    Mono<SignatureRequest> findByEvidenceIdAndRequestedUserIdAndStatus(UUID evidenceId, Long requestedUserId, SignatureRequestStatus status);

    /** The guest request a signing link points to (looked up by the SHA-256 of the link's token). */
    Mono<SignatureRequest> findByGuestTokenHash(String guestTokenHash);

    /** An open guest request for this document and email, whatever the email's letter case. */
    @Query("SELECT * FROM signature_requests WHERE evidence_id = :evidenceId AND lower(guest_email) = lower(:email) "
            + "AND status = 'PENDING' LIMIT 1")
    Mono<SignatureRequest> findPendingGuestRequest(UUID evidenceId, String email);
}
