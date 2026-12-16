package com.pulsewallet.pulsewallet.dto;

import java.util.List;

import com.pulsewallet.pulsewallet.dto.BankIngestionDtos.ParsedTransactionDto;

public class AiAssistantDtos {

    public record AiChatRequest(
            String message,
            String query,
            String language, // en, hi, mr
            List<String> conversationHistory,
            String apiKey) {

        public AiChatRequest(String message, String language, List<String> conversationHistory) {
            this(message, null, language, conversationHistory, null);
        }

        public AiChatRequest(String message, String language, List<String> conversationHistory, String apiKey) {
            this(message, null, language, conversationHistory, apiKey);
        }

        @Override
        public String message() {
            if (message != null && !message.isBlank()) {
                return message;
            }
            return query != null ? query : "";
        }
    }

    public record AiChatResponse(
            String reply,
            String language,
            String intent,
            List<String> suggestedQuickPrompts,
            ParsedTransactionDto stagedTransaction) {}
}
