package kr.ktb.zura.needu.anonymouschat.service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import kr.ktb.zura.needu.anonymouschat.dto.request.AnonymousMessageSearchCondition;
import kr.ktb.zura.needu.anonymouschat.dto.request.SendAnonymousMessageRequest;
import kr.ktb.zura.needu.anonymouschat.dto.response.AnonymousMessageListResponse;
import kr.ktb.zura.needu.anonymouschat.dto.response.AnonymousMessageSummaryResponse;
import kr.ktb.zura.needu.anonymouschat.entity.AnonymousMessage;
import kr.ktb.zura.needu.anonymouschat.entity.AnonymousRoom;
import kr.ktb.zura.needu.anonymouschat.exception.AnonymousChatErrorCode;
import kr.ktb.zura.needu.anonymouschat.repository.AnonymousMessageRepository;
import kr.ktb.zura.needu.anonymouschat.repository.AnonymousRoomRepository;
import kr.ktb.zura.needu.anonymouschat.support.ForbiddenWordMasker;
import kr.ktb.zura.needu.anonymouschat.type.AnonymousMessageSender;
import kr.ktb.zura.needu.anonymouschat.type.AnonymousRoomEndedReason;
import kr.ktb.zura.needu.anonymouschat.type.AnonymousRoomStatus;
import kr.ktb.zura.needu.common.exception.BusinessException;
import kr.ktb.zura.needu.common.exception.CommonErrorCode;
import kr.ktb.zura.needu.common.exception.TooManyRequestsException;
import kr.ktb.zura.needu.common.ratelimit.EventRateLimiter;
import kr.ktb.zura.needu.common.response.CursorPageResponse;
import kr.ktb.zura.needu.common.response.RetryAfterResponse;
import kr.ktb.zura.needu.user.exception.UserErrorCode;
import kr.ktb.zura.needu.user.service.UserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Limit;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class AnonymousMessageServiceTest {

    private static final Long ROOM_ID = 1L;
    private static final Long QUESTIONER_ID = 100L;
    private static final Long RECIPIENT_ID = 200L;
    private static final Long MESSAGE_ID = 501L;
    private static final String SEND_MESSAGE_RATE_LIMIT_EVENT = "anonymous-chat-message-send";

    @Mock
    private AnonymousChatService anonymousChatService;

    @Mock
    private AnonymousRoomRepository anonymousRoomRepository;

    @Mock
    private AnonymousMessageRepository anonymousMessageRepository;

    @Spy
    private ForbiddenWordMasker forbiddenWordMasker = new ForbiddenWordMasker();

    @Mock
    private UserService userService;

    @Mock
    private EventRateLimiter eventRateLimiter;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private Clock clock;

    @InjectMocks
    private AnonymousMessageService anonymousMessageService;

    @Test
    void participant_sendMessage_savesMessageAndPublishesSavedEvent() {
        AnonymousRoom room = givenParticipatingRoom(QUESTIONER_ID);
        SendAnonymousMessageRequest request = sendRequest();
        given(anonymousMessageRepository.findByRoomIdAndSenderUserIdAndClientMessageId(
                ROOM_ID, QUESTIONER_ID, request.clientMessageId())).willReturn(Optional.empty());
        given(anonymousMessageRepository.saveAndFlush(any(AnonymousMessage.class))).willAnswer(invocation -> {
            AnonymousMessage saved = invocation.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", MESSAGE_ID);
            ReflectionTestUtils.setField(saved, "createdAt", LocalDateTime.of(2026, 10, 28, 1, 0));
            return saved;
        });

        anonymousMessageService.sendMessage(QUESTIONER_ID, ROOM_ID, request);

        verify(eventRateLimiter).validateWithinLimit(SEND_MESSAGE_RATE_LIMIT_EVENT, QUESTIONER_ID);
        verify(anonymousRoomRepository).updateLastActivityAt(ROOM_ID, LocalDateTime.of(2026, 10, 28, 1, 0));
        AnonymousMessageSavedEvent event = capturePublishedEvent();
        assertThat(event.roomId()).isEqualTo(room.getId());
        assertThat(event.senderUserId()).isEqualTo(QUESTIONER_ID);
        assertThat(event.partnerUserId()).isEqualTo(RECIPIENT_ID);
        assertThat(event.messageId()).isEqualTo(MESSAGE_ID);
        assertThat(event.clientMessageId()).isEqualTo(request.clientMessageId());
        assertThat(event.content()).isEqualTo(request.content());
        assertThat(event.duplicated()).isFalse();
    }

    @Test
    void forbiddenWordContent_sendMessage_savesAndPublishesMaskedContent() {
        givenParticipatingRoom(QUESTIONER_ID);
        SendAnonymousMessageRequest request = new SendAnonymousMessageRequest(UUID.randomUUID(), "이 씨발 뭐야");
        given(anonymousMessageRepository.findByRoomIdAndSenderUserIdAndClientMessageId(
                ROOM_ID, QUESTIONER_ID, request.clientMessageId())).willReturn(Optional.empty());
        given(anonymousMessageRepository.saveAndFlush(any(AnonymousMessage.class)))
                .willAnswer(invocation -> invocation.getArgument(0));

        anonymousMessageService.sendMessage(QUESTIONER_ID, ROOM_ID, request);

        ArgumentCaptor<AnonymousMessage> savedCaptor = ArgumentCaptor.forClass(AnonymousMessage.class);
        verify(anonymousMessageRepository).saveAndFlush(savedCaptor.capture());
        assertThat(savedCaptor.getValue().getContent()).isEqualTo("이 ** 뭐야");
        assertThat(capturePublishedEvent().content()).isEqualTo("이 ** 뭐야");
    }

    @Test
    void recipient_sendMessage_publishesQuestionerAsPartner() {
        givenParticipatingRoom(RECIPIENT_ID);
        given(anonymousMessageRepository.findByRoomIdAndSenderUserIdAndClientMessageId(
                anyLong(), anyLong(), any())).willReturn(Optional.empty());
        given(anonymousMessageRepository.saveAndFlush(any(AnonymousMessage.class)))
                .willAnswer(invocation -> invocation.getArgument(0));

        anonymousMessageService.sendMessage(RECIPIENT_ID, ROOM_ID, sendRequest());

        assertThat(capturePublishedEvent().partnerUserId()).isEqualTo(QUESTIONER_ID);
    }

    @Test
    void sentClientMessageId_sendMessage_publishesDuplicatedEventWithoutSaving() {
        AnonymousRoom room = givenParticipatingRoom(QUESTIONER_ID);
        SendAnonymousMessageRequest request = sendRequest();
        AnonymousMessage sentMessage = message(room, MESSAGE_ID, QUESTIONER_ID);
        given(anonymousMessageRepository.findByRoomIdAndSenderUserIdAndClientMessageId(
                ROOM_ID, QUESTIONER_ID, request.clientMessageId())).willReturn(Optional.of(sentMessage));

        anonymousMessageService.sendMessage(QUESTIONER_ID, ROOM_ID, request);

        verify(anonymousMessageRepository, never()).saveAndFlush(any());
        verify(anonymousRoomRepository, never()).updateLastActivityAt(anyLong(), any());
        AnonymousMessageSavedEvent event = capturePublishedEvent();
        assertThat(event.messageId()).isEqualTo(MESSAGE_ID);
        assertThat(event.duplicated()).isTrue();
    }

    @Test
    void endedRoom_sendMessage_throwsBeforeFindingDuplicatedMessage() {
        willThrow(new BusinessException(AnonymousChatErrorCode.ANONYMOUS_CHAT_ROOM_ENDED))
                .given(anonymousChatService).findParticipatingRoom(QUESTIONER_ID, ROOM_ID);

        assertThatThrownBy(() -> anonymousMessageService.sendMessage(QUESTIONER_ID, ROOM_ID, sendRequest()))
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        assertThat(exception.getErrorCode())
                                .isEqualTo(AnonymousChatErrorCode.ANONYMOUS_CHAT_ROOM_ENDED));

        verifyNoInteractions(anonymousMessageRepository, eventPublisher);
    }

    @Test
    void endedRoom_sendMessage_throwsRoomEndedWithoutSaving() {
        AnonymousRoom room = givenParticipatingRoom(QUESTIONER_ID);
        room.end(RECIPIENT_ID, LocalDateTime.of(2026, 10, 28, 2, 0));
        given(anonymousMessageRepository.findByRoomIdAndSenderUserIdAndClientMessageId(
                anyLong(), anyLong(), any())).willReturn(Optional.empty());

        assertThatThrownBy(() -> anonymousMessageService.sendMessage(QUESTIONER_ID, ROOM_ID, sendRequest()))
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        assertThat(exception.getErrorCode())
                                .isEqualTo(AnonymousChatErrorCode.ANONYMOUS_CHAT_ROOM_ENDED));
        verify(anonymousMessageRepository, never()).saveAndFlush(any());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void partnerLeft_sendMessage_throwsPartnerLeftWithoutSaving() {
        AnonymousRoom room = givenParticipatingRoom(QUESTIONER_ID);
        room.leave(RECIPIENT_ID, LocalDateTime.now());
        given(anonymousMessageRepository.findByRoomIdAndSenderUserIdAndClientMessageId(
                anyLong(), anyLong(), any())).willReturn(Optional.empty());
        willThrow(new BusinessException(AnonymousChatErrorCode.ANONYMOUS_CHAT_PARTNER_LEFT))
                .given(anonymousChatService).validatePartnerJoined(room, QUESTIONER_ID);

        assertThatThrownBy(() -> anonymousMessageService.sendMessage(QUESTIONER_ID, ROOM_ID, sendRequest()))
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        assertThat(exception.getErrorCode())
                                .isEqualTo(AnonymousChatErrorCode.ANONYMOUS_CHAT_PARTNER_LEFT));
        verify(anonymousMessageRepository, never()).saveAndFlush(any());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void concurrentSameClientMessageId_sendMessage_throwsTooManyRequestsWithoutPublishing() {
        givenParticipatingRoom(QUESTIONER_ID);
        given(anonymousMessageRepository.findByRoomIdAndSenderUserIdAndClientMessageId(
                anyLong(), anyLong(), any())).willReturn(Optional.empty());
        given(anonymousMessageRepository.saveAndFlush(any(AnonymousMessage.class)))
                .willThrow(new DataIntegrityViolationException("duplicated"));

        assertThatThrownBy(() -> anonymousMessageService.sendMessage(QUESTIONER_ID, ROOM_ID, sendRequest()))
                .isInstanceOf(TooManyRequestsException.class);
        verify(anonymousRoomRepository, never()).updateLastActivityAt(anyLong(), any());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void sendLimitExceeded_sendMessage_throwsTooManyRequestsWithoutQueryingRoom() {
        willThrow(new TooManyRequestsException(1))
                .given(eventRateLimiter).validateWithinLimit(SEND_MESSAGE_RATE_LIMIT_EVENT, QUESTIONER_ID);

        assertThatThrownBy(() -> anonymousMessageService.sendMessage(QUESTIONER_ID, ROOM_ID, sendRequest()))
                .isInstanceOfSatisfying(TooManyRequestsException.class, exception ->
                        assertThat(exception.getData()).isEqualTo(new RetryAfterResponse(1)));
        verifyNoInteractions(userService, anonymousChatService, anonymousMessageRepository, eventPublisher);
    }

    @Test
    void sentClientMessageId_sendMessage_countsResendTowardLimit() {
        AnonymousRoom room = givenParticipatingRoom(QUESTIONER_ID);
        SendAnonymousMessageRequest request = sendRequest();
        given(anonymousMessageRepository.findByRoomIdAndSenderUserIdAndClientMessageId(
                ROOM_ID, QUESTIONER_ID, request.clientMessageId()))
                .willReturn(Optional.of(message(room, MESSAGE_ID, QUESTIONER_ID)));

        anonymousMessageService.sendMessage(QUESTIONER_ID, ROOM_ID, request);

        verify(eventRateLimiter).validateWithinLimit(SEND_MESSAGE_RATE_LIMIT_EVENT, QUESTIONER_ID);
    }

    @Test
    void nonParticipant_sendMessage_throwsForbiddenWithoutSaving() {
        willThrow(new BusinessException(AnonymousChatErrorCode.ANONYMOUS_CHAT_ROOM_FORBIDDEN))
                .given(anonymousChatService).findParticipatingRoom(300L, ROOM_ID);

        assertThatThrownBy(() -> anonymousMessageService.sendMessage(300L, ROOM_ID, sendRequest()))
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        assertThat(exception.getErrorCode())
                                .isEqualTo(AnonymousChatErrorCode.ANONYMOUS_CHAT_ROOM_FORBIDDEN));
        verifyNoInteractions(anonymousMessageRepository, eventPublisher);
    }

    @Test
    void inactiveUser_sendMessage_throwsWithoutQueryingRoom() {
        willThrow(new BusinessException(UserErrorCode.USER_BLOCKED))
                .given(userService).validateActiveUser(QUESTIONER_ID);

        assertThatThrownBy(() -> anonymousMessageService.sendMessage(QUESTIONER_ID, ROOM_ID, sendRequest()))
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        assertThat(exception.getErrorCode()).isEqualTo(UserErrorCode.USER_BLOCKED));
        verifyNoInteractions(anonymousChatService, anonymousMessageRepository, eventPublisher);
    }

    @Test
    void questionerReadPositionAdvanced_readMessages_publishesReadEventToRecipient() {
        givenParticipatingRoom(QUESTIONER_ID);
        given(anonymousMessageRepository.existsByIdAndRoomId(MESSAGE_ID, ROOM_ID)).willReturn(true);
        given(anonymousRoomRepository.updateQuestionerLastReadMessageId(ROOM_ID, MESSAGE_ID)).willReturn(1);
        givenNow(Instant.parse("2026-10-28T01:05:00Z"));

        anonymousMessageService.readMessages(QUESTIONER_ID, ROOM_ID, MESSAGE_ID);

        verify(eventPublisher).publishEvent(new AnonymousReadPositionUpdatedEvent(
                ROOM_ID, RECIPIENT_ID, MESSAGE_ID, LocalDateTime.of(2026, 10, 28, 1, 5)));
    }

    @Test
    void recipientReadPositionAdvanced_readMessages_publishesReadEventToQuestioner() {
        givenParticipatingRoom(RECIPIENT_ID);
        given(anonymousMessageRepository.existsByIdAndRoomId(MESSAGE_ID, ROOM_ID)).willReturn(true);
        given(anonymousRoomRepository.updateRecipientLastReadMessageId(ROOM_ID, MESSAGE_ID)).willReturn(1);
        givenNow(Instant.parse("2026-10-28T01:05:00Z"));

        anonymousMessageService.readMessages(RECIPIENT_ID, ROOM_ID, MESSAGE_ID);

        verify(eventPublisher).publishEvent(new AnonymousReadPositionUpdatedEvent(
                ROOM_ID, QUESTIONER_ID, MESSAGE_ID, LocalDateTime.of(2026, 10, 28, 1, 5)));
    }

    @Test
    void readPositionNotAdvanced_readMessages_doesNotPublishReadEvent() {
        givenParticipatingRoom(QUESTIONER_ID);
        given(anonymousMessageRepository.existsByIdAndRoomId(MESSAGE_ID, ROOM_ID)).willReturn(true);
        given(anonymousRoomRepository.updateQuestionerLastReadMessageId(ROOM_ID, MESSAGE_ID)).willReturn(0);

        anonymousMessageService.readMessages(QUESTIONER_ID, ROOM_ID, MESSAGE_ID);

        verifyNoInteractions(eventPublisher);
    }

    @Test
    void questioner_readMessages_updatesQuestionerReadPosition() {
        givenParticipatingRoom(QUESTIONER_ID);
        given(anonymousMessageRepository.existsByIdAndRoomId(MESSAGE_ID, ROOM_ID)).willReturn(true);

        anonymousMessageService.readMessages(QUESTIONER_ID, ROOM_ID, MESSAGE_ID);

        verify(userService).validateActiveUser(QUESTIONER_ID);
        verify(anonymousRoomRepository).updateQuestionerLastReadMessageId(ROOM_ID, MESSAGE_ID);
        verify(anonymousRoomRepository, never()).updateRecipientLastReadMessageId(anyLong(), anyLong());
    }

    @Test
    void recipient_readMessages_updatesRecipientReadPosition() {
        givenParticipatingRoom(RECIPIENT_ID);
        given(anonymousMessageRepository.existsByIdAndRoomId(MESSAGE_ID, ROOM_ID)).willReturn(true);

        anonymousMessageService.readMessages(RECIPIENT_ID, ROOM_ID, MESSAGE_ID);

        verify(anonymousRoomRepository).updateRecipientLastReadMessageId(ROOM_ID, MESSAGE_ID);
        verify(anonymousRoomRepository, never()).updateQuestionerLastReadMessageId(anyLong(), anyLong());
    }

    @Test
    void messageNotInRoom_readMessages_throwsInvalidInputWithoutUpdating() {
        givenParticipatingRoom(QUESTIONER_ID);
        given(anonymousMessageRepository.existsByIdAndRoomId(MESSAGE_ID, ROOM_ID)).willReturn(false);

        assertThatThrownBy(() -> anonymousMessageService.readMessages(QUESTIONER_ID, ROOM_ID, MESSAGE_ID))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.COMMON_INVALID_INPUT);

        verifyNoInteractions(anonymousRoomRepository);
    }

    @Test
    void nonParticipant_readMessages_throwsForbiddenWithoutUpdating() {
        given(anonymousChatService.findParticipatingRoom(QUESTIONER_ID, ROOM_ID))
                .willThrow(new BusinessException(AnonymousChatErrorCode.ANONYMOUS_CHAT_ROOM_FORBIDDEN));

        assertThatThrownBy(() -> anonymousMessageService.readMessages(QUESTIONER_ID, ROOM_ID, MESSAGE_ID))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(AnonymousChatErrorCode.ANONYMOUS_CHAT_ROOM_FORBIDDEN);

        verifyNoInteractions(anonymousMessageRepository, anonymousRoomRepository);
    }

    @Test
    void inactiveUser_readMessages_throwsWithoutQueryingRoom() {
        willThrow(new BusinessException(UserErrorCode.USER_BLOCKED))
                .given(userService).validateActiveUser(QUESTIONER_ID);

        assertThatThrownBy(() -> anonymousMessageService.readMessages(QUESTIONER_ID, ROOM_ID, MESSAGE_ID))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(UserErrorCode.USER_BLOCKED);

        verifyNoInteractions(anonymousChatService, anonymousMessageRepository, anonymousRoomRepository);
    }

    @Test
    void moreMessagesThanSize_findAllMessages_returnsPageWithNextCursor() {
        AnonymousRoom room = givenParticipatingRoom(QUESTIONER_ID);
        given(anonymousMessageRepository.findAllLatestByRoomId(ROOM_ID, null, Limit.of(3))).willReturn(List.of(
                message(room, 103L, QUESTIONER_ID),
                message(room, 102L, RECIPIENT_ID),
                message(room, 101L, QUESTIONER_ID)));

        CursorPageResponse<AnonymousMessageSummaryResponse> page = findMessagePage(
                QUESTIONER_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 2, null));

        verify(userService).validateActiveUser(QUESTIONER_ID);
        assertThat(page.items()).extracting(AnonymousMessageSummaryResponse::messageId).containsExactly(103L, 102L);
        assertThat(page.items()).extracting(AnonymousMessageSummaryResponse::sender)
                .containsExactly(AnonymousMessageSender.ME, AnonymousMessageSender.OTHER);
        assertThat(page.hasNext()).isTrue();
        assertThat(AnonymousMessageCursor.decode(page.nextCursor()).messageId()).isEqualTo(102L);
    }

    @Test
    void mixedSenders_findAllMessages_exposesClientMessageIdOnlyForMyMessages() {
        AnonymousRoom room = givenParticipatingRoom(QUESTIONER_ID);
        AnonymousMessage myMessage = message(room, 102L, QUESTIONER_ID);
        AnonymousMessage partnerMessage = message(room, 101L, RECIPIENT_ID);
        given(anonymousMessageRepository.findAllLatestByRoomId(ROOM_ID, null, Limit.of(21)))
                .willReturn(List.of(myMessage, partnerMessage));

        CursorPageResponse<AnonymousMessageSummaryResponse> page = findMessagePage(
                QUESTIONER_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 20, null));

        assertThat(page.items()).extracting(AnonymousMessageSummaryResponse::clientMessageId)
                .containsExactly(myMessage.getClientMessageId(), null);
    }

    @Test
    void lastPage_findAllMessages_returnsWithoutNextCursor() {
        AnonymousRoom room = givenParticipatingRoom(QUESTIONER_ID);
        given(anonymousMessageRepository.findAllLatestByRoomId(ROOM_ID, null, Limit.of(3)))
                .willReturn(List.of(message(room, 101L, QUESTIONER_ID)));

        CursorPageResponse<AnonymousMessageSummaryResponse> page = findMessagePage(
                QUESTIONER_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 2, null));

        assertThat(page.items()).hasSize(1);
        assertThat(page.hasNext()).isFalse();
        assertThat(page.nextCursor()).isNull();
    }

    @Test
    void cursorGiven_findAllMessages_queriesMessagesBeforeCursor() {
        givenParticipatingRoom(QUESTIONER_ID);
        String cursor = new AnonymousMessageCursor(101L).encode();
        given(anonymousMessageRepository.findAllLatestByRoomId(ROOM_ID, 101L, Limit.of(21))).willReturn(List.of());

        CursorPageResponse<AnonymousMessageSummaryResponse> page = findMessagePage(
                QUESTIONER_ID, ROOM_ID, new AnonymousMessageSearchCondition(cursor, 20, null));

        assertThat(page.items()).isEmpty();
        assertThat(page.hasNext()).isFalse();
    }

    @Test
    void partnerReadPosition_findAllMessages_countsOnlyMyMessagesAfterItAsUnread() {
        AnonymousRoom room = givenParticipatingRoom(RECIPIENT_ID);
        ReflectionTestUtils.setField(room, "questionerLastReadMessageId", 102L);
        given(anonymousMessageRepository.findAllLatestByRoomId(ROOM_ID, null, Limit.of(21))).willReturn(List.of(
                message(room, 104L, RECIPIENT_ID),
                message(room, 103L, QUESTIONER_ID),
                message(room, 102L, RECIPIENT_ID)));

        CursorPageResponse<AnonymousMessageSummaryResponse> page = findMessagePage(
                RECIPIENT_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 20, null));

        assertThat(page.items()).extracting(AnonymousMessageSummaryResponse::unreadCount)
                .containsExactly(1, 0, 0);
    }

    @Test
    void partnerNeverRead_findAllMessages_countsAllMyMessagesAsUnread() {
        AnonymousRoom room = givenParticipatingRoom(QUESTIONER_ID);
        given(anonymousMessageRepository.findAllLatestByRoomId(ROOM_ID, null, Limit.of(21))).willReturn(List.of(
                message(room, 102L, RECIPIENT_ID),
                message(room, 101L, QUESTIONER_ID)));

        CursorPageResponse<AnonymousMessageSummaryResponse> page = findMessagePage(
                QUESTIONER_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 20, null));

        assertThat(page.items()).extracting(AnonymousMessageSummaryResponse::unreadCount)
                .containsExactly(0, 1);
    }

    @Test
    void afterMessageIdWithMoreMessagesThanSize_findAllMessages_returnsAscendingPageWithoutNextCursor() {
        AnonymousRoom room = givenParticipatingRoom(QUESTIONER_ID);
        given(anonymousMessageRepository.findAllAfterByRoomId(ROOM_ID, 100L, Limit.of(3))).willReturn(List.of(
                message(room, 101L, QUESTIONER_ID),
                message(room, 102L, RECIPIENT_ID),
                message(room, 103L, QUESTIONER_ID)));

        CursorPageResponse<AnonymousMessageSummaryResponse> page = findMessagePage(
                QUESTIONER_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 2, 100L));

        assertThat(page.items()).extracting(AnonymousMessageSummaryResponse::messageId).containsExactly(101L, 102L);
        assertThat(page.hasNext()).isTrue();
        assertThat(page.nextCursor()).isNull();
        verify(anonymousMessageRepository, never()).findAllLatestByRoomId(anyLong(), any(), any());
    }

    @Test
    void afterMessageIdLastPage_findAllMessages_returnsWithoutNext() {
        AnonymousRoom room = givenParticipatingRoom(QUESTIONER_ID);
        given(anonymousMessageRepository.findAllAfterByRoomId(ROOM_ID, 100L, Limit.of(3)))
                .willReturn(List.of(message(room, 101L, QUESTIONER_ID), message(room, 102L, RECIPIENT_ID)));

        CursorPageResponse<AnonymousMessageSummaryResponse> page = findMessagePage(
                QUESTIONER_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 2, 100L));

        assertThat(page.items()).extracting(AnonymousMessageSummaryResponse::messageId).containsExactly(101L, 102L);
        assertThat(page.hasNext()).isFalse();
        assertThat(page.nextCursor()).isNull();
    }

    @Test
    void afterMessageIdNonParticipant_findAllMessages_throwsForbiddenWithoutQueryingMessages() {
        given(anonymousChatService.findParticipatingRoom(QUESTIONER_ID, ROOM_ID))
                .willThrow(new BusinessException(AnonymousChatErrorCode.ANONYMOUS_CHAT_ROOM_FORBIDDEN));

        assertThatThrownBy(() -> anonymousMessageService.findAllMessages(
                QUESTIONER_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 20, 100L)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(AnonymousChatErrorCode.ANONYMOUS_CHAT_ROOM_FORBIDDEN);

        verifyNoInteractions(anonymousMessageRepository);
    }

    @Test
    void malformedCursor_findAllMessages_throwsInvalidRequest() {
        givenParticipatingRoom(QUESTIONER_ID);

        assertThatThrownBy(() -> anonymousMessageService.findAllMessages(
                QUESTIONER_ID, ROOM_ID, new AnonymousMessageSearchCondition("not-base64!!", 20, null)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.COMMON_INVALID_REQUEST);

        verifyNoInteractions(anonymousMessageRepository);
    }

    @Test
    void nonParticipant_findAllMessages_throwsForbiddenWithoutQueryingMessages() {
        given(anonymousChatService.findParticipatingRoom(QUESTIONER_ID, ROOM_ID))
                .willThrow(new BusinessException(AnonymousChatErrorCode.ANONYMOUS_CHAT_ROOM_FORBIDDEN));

        assertThatThrownBy(() -> anonymousMessageService.findAllMessages(
                QUESTIONER_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 20, null)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(AnonymousChatErrorCode.ANONYMOUS_CHAT_ROOM_FORBIDDEN);

        verifyNoInteractions(anonymousMessageRepository);
    }

    @Test
    void inactiveUser_findAllMessages_throwsWithoutQueryingRoom() {
        willThrow(new BusinessException(UserErrorCode.USER_BLOCKED))
                .given(userService).validateActiveUser(QUESTIONER_ID);

        assertThatThrownBy(() -> anonymousMessageService.findAllMessages(
                QUESTIONER_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 20, null)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(UserErrorCode.USER_BLOCKED);

        verifyNoInteractions(anonymousChatService, anonymousMessageRepository);
    }

    @Test
    void recipient_findAllMessages_returnsTargetNameForReceivedRoom() {
        AnonymousRoom room = givenParticipatingRoom(RECIPIENT_ID);
        given(anonymousChatService.findTargetName(room, false)).willReturn("익명의 수달");
        given(anonymousMessageRepository.findAllLatestByRoomId(ROOM_ID, null, Limit.of(21))).willReturn(List.of());

        AnonymousMessageListResponse response = anonymousMessageService.findAllMessages(
                RECIPIENT_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 20, null));

        assertThat(response.targetName()).isEqualTo("익명의 수달");
    }

    @Test
    void questioner_findAllMessages_returnsTargetNameForAskedRoom() {
        AnonymousRoom room = givenParticipatingRoom(QUESTIONER_ID);
        given(anonymousChatService.findTargetName(room, true)).willReturn("지호");
        given(anonymousMessageRepository.findAllLatestByRoomId(ROOM_ID, null, Limit.of(21))).willReturn(List.of());

        AnonymousMessageListResponse response = anonymousMessageService.findAllMessages(
                QUESTIONER_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 20, null));

        assertThat(response.targetName()).isEqualTo("지호");
    }

    @Test
    void activeRoom_findAllMessages_returnsActiveStatusWithoutEndInfo() {
        givenParticipatingRoom(QUESTIONER_ID);
        given(anonymousMessageRepository.findAllLatestByRoomId(ROOM_ID, null, Limit.of(21))).willReturn(List.of());

        AnonymousMessageListResponse response = anonymousMessageService.findAllMessages(
                QUESTIONER_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 20, null));

        assertThat(response.roomStatus()).isEqualTo(AnonymousRoomStatus.ACTIVE);
        assertThat(response.endedReason()).isNull();
        assertThat(response.endedAt()).isNull();
    }

    @Test
    void roomEndedByMe_findAllMessages_returnsMeLeftWithEndedAt() {
        AnonymousRoom room = givenParticipatingRoom(QUESTIONER_ID);
        room.end(QUESTIONER_ID, LocalDateTime.of(2026, 10, 25, 8, 30));
        given(anonymousMessageRepository.findAllLatestByRoomId(ROOM_ID, null, Limit.of(21))).willReturn(List.of());

        AnonymousMessageListResponse response = anonymousMessageService.findAllMessages(
                QUESTIONER_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 20, null));

        assertThat(response.roomStatus()).isEqualTo(AnonymousRoomStatus.ENDED);
        assertThat(response.endedReason()).isEqualTo(AnonymousRoomEndedReason.ME_LEFT);
        assertThat(response.endedAt()).isEqualTo(OffsetDateTime.parse("2026-10-25T17:30:00+09:00"));
    }

    @Test
    void roomEndedByPartner_findAllMessages_returnsPartnerLeft() {
        AnonymousRoom room = givenParticipatingRoom(RECIPIENT_ID);
        room.end(QUESTIONER_ID, LocalDateTime.of(2026, 10, 25, 8, 30));
        given(anonymousMessageRepository.findAllLatestByRoomId(ROOM_ID, null, Limit.of(21))).willReturn(List.of());

        AnonymousMessageListResponse response = anonymousMessageService.findAllMessages(
                RECIPIENT_ID, ROOM_ID, new AnonymousMessageSearchCondition(null, 20, null));

        assertThat(response.roomStatus()).isEqualTo(AnonymousRoomStatus.ENDED);
        assertThat(response.endedReason()).isEqualTo(AnonymousRoomEndedReason.PARTNER_LEFT);
    }

    private CursorPageResponse<AnonymousMessageSummaryResponse> findMessagePage(
            Long userId, Long roomId, AnonymousMessageSearchCondition condition) {
        return anonymousMessageService.findAllMessages(userId, roomId, condition).page();
    }

    private void givenNow(Instant now) {
        given(clock.instant()).willReturn(now);
        given(clock.getZone()).willReturn(ZoneOffset.UTC);
    }

    private static SendAnonymousMessageRequest sendRequest() {
        return new SendAnonymousMessageRequest(UUID.randomUUID(), "안녕하세요");
    }

    private AnonymousMessageSavedEvent capturePublishedEvent() {
        ArgumentCaptor<AnonymousMessageSavedEvent> captor = ArgumentCaptor.forClass(AnonymousMessageSavedEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        return captor.getValue();
    }

    private AnonymousRoom givenParticipatingRoom(Long userId) {
        AnonymousRoom room = new AnonymousRoom(10L, QUESTIONER_ID, RECIPIENT_ID, "익명의 수달", "otter", "mint");
        ReflectionTestUtils.setField(room, "id", ROOM_ID);
        given(anonymousChatService.findParticipatingRoom(userId, ROOM_ID)).willReturn(room);
        return room;
    }

    private static AnonymousMessage message(AnonymousRoom room, Long messageId, Long senderUserId) {
        AnonymousMessage message = new AnonymousMessage(room, senderUserId, UUID.randomUUID(), "메시지 " + messageId);
        ReflectionTestUtils.setField(message, "id", messageId);
        ReflectionTestUtils.setField(message, "createdAt", LocalDateTime.of(2026, 10, 24, 1, 0));
        return message;
    }
}
