package com.haloticket.event_service.shared.authz;

/** Các quyền chi tiết trong một sự kiện (sửa sự kiện, chính sách, voucher, thành viên, tài chính, chợ vé, đơn hàng, thống kê, check-in). */
public enum Permission {
    EVENT_EDIT,
    POLICY_WRITE,
    POLICY_READ,
    VOUCHER_MANAGE,
    MEMBERS_VIEW,
    MEMBERS_MANAGE,
    OWNER_TRANSFER,
    FINANCE,
    MARKETPLACE_MODERATE,
    MARKETPLACE_VIEW,
    ORDERS_VIEW,
    ANALYTICS_VIEW,
    CHECKIN_SCAN,
    CHECKIN_VIEW,
    /** Write blog posts that link this event. Held by OWNER and ADMIN members, never by MANAGER or CHECKIN_STAFF. */
    BLOG_MANAGE,
    REVIEW_READ,
    REVIEW_REPLY,
    REVIEW_REPLY_UPDATE,
    REVIEW_REPLY_DELETE,
    REVIEW_REPORT,
    QUESTION_READ,
    QUESTION_REPLY
}
