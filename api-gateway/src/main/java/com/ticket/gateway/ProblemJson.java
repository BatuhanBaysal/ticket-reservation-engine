package com.ticket.gateway;

final class ProblemJson {

    private ProblemJson() {
    }

    static String of(int status, String title, String detail, String instance) {
        return "{\"type\":\"about:blank\",\"title\":" + quote(title)
            + ",\"status\":" + status
            + ",\"detail\":" + quote(detail)
            + ",\"instance\":" + quote(instance) + "}";
    }

    private static String quote(String value) {
        StringBuilder text = new StringBuilder("\"");
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> text.append("\\\"");
                case '\\' -> text.append("\\\\");
                case '\n' -> text.append("\\n");
                case '\r' -> text.append("\\r");
                case '\t' -> text.append("\\t");
                default -> {
                    if (character < 0x20) {
                        text.append(String.format("\\u%04x", (int) character));
                    } else {
                        text.append(character);
                    }
                }
            }
        }
        return text.append('"').toString();
    }
}
