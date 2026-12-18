package kr.ktb.zura.needu.aichat.sse;

public record AiChatErrorEvent(
        Long userMessageId,
        int attempt,
        String message,
        boolean retryable,
        boolean restartRequired
) {
}
