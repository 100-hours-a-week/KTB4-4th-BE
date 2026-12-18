package kr.ktb.zura.needu.aichat.sse;

public record AiChatDeltaEvent(Long userMessageId, int attempt, int index, String text) {
}
