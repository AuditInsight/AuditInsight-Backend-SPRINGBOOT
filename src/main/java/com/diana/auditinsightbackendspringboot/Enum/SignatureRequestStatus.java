package com.diana.auditinsightbackendspringboot.Enum;

public enum SignatureRequestStatus {
    PENDING,
    SIGNED,
    DECLINED,
    /** Withdrawn by a member before it was answered (guest links only); the link stops working. */
    CANCELLED
}
