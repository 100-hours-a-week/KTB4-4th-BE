package kr.ktb.zura.needu.anonymouschat.dto.response;

import java.time.OffsetDateTime;
import java.util.UUID;
import kr.ktb.zura.needu.anonymouschat.entity.AnonymousMessage;
import kr.ktb.zura.needu.anonymouschat.support.AnonymousChatTime;
import kr.ktb.zura.needu.anonymouschat.type.AnonymousMessageSender;

public record AnonymousMessageSummaryResponse(
        Long messageId,
        UUID clientMessageId,
        AnonymousMessageSender sender,
        String content,
        int unreadCount,
        OffsetDateTime sentAt
) {

    public static AnonymousMessageSummaryResponse from(
            AnonymousMessage message, Long viewerUserId, Long partnerLastReadMessageId) {
        AnonymousMessageSender sender = AnonymousMessageSender.of(message.getSenderUserId(), viewerUserId);
        boolean isMine = sender == AnonymousMessageSender.ME;
        boolean unreadByPartner = isMine
                && (partnerLastReadMessageId == null || message.getId() > partnerLastReadMessageId);
        return new AnonymousMessageSummaryResponse(
                message.getId(),
                isMine ? message.getClientMessageId() : null,
                sender,
                message.getContent(),
                unreadByPartner ? 1 : 0,
                AnonymousChatTime.toKst(message.getCreatedAt())
        );
    }
}
