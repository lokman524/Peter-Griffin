package org.petergriffin.backend.dialogue;

import java.util.Locale;

/**
 * Dialogue LLM providers selectable through {@code LLM_PROVIDER}
 * (case-insensitive, blank defaults to {@link #OPENCODE}).
 */
public enum LlmProvider {
    OPENCODE("opencode"),
    OPENAI("openai"),
    ANTHROPIC("anthropic"),
    GEMINI("gemini"),
    AZURE_OPENAI("azure-openai");

    private final String id;

    LlmProvider(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public static LlmProvider parse(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return OPENCODE;
        }
        return switch (value) {
            case "opencode" -> OPENCODE;
            case "openai", "openai-compatible" -> OPENAI;
            case "anthropic", "claude" -> ANTHROPIC;
            case "gemini", "google" -> GEMINI;
            case "azure-openai", "azure" -> AZURE_OPENAI;
            default -> throw new DialogueServiceException(
                    "unknown LLM_PROVIDER '" + raw.trim() + "'; allowed values: "
                            + "opencode, openai (alias openai-compatible), "
                            + "anthropic (alias claude), gemini (alias google), "
                            + "azure-openai (alias azure)");
        };
    }
}
