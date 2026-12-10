package vn.io.devhub.qwen.rust;

/** Bộ sinh JSON nhỏ, tự viết — không dependency runtime, escape đúng chuẩn. */
public final class Jsons {

    private Jsons() {}

    public static StringBuilder str(StringBuilder sb, String value) {
        if (value == null) {
            sb.append("null");
            return sb;
        }
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb;
    }

    public static StringBuilder num(StringBuilder sb, String key, long value) {
        sb.append('"').append(key).append("\":").append(value);
        return sb;
    }

    public static StringBuilder num(StringBuilder sb, String key, double value) {
        sb.append('"').append(key).append("\":");
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            sb.append('0'); // JSON không có NaN/Infinity — thay 0 an toàn
        } else {
            sb.append(value);
        }
        return sb;
    }

    public static StringBuilder bool(StringBuilder sb, String key, boolean value) {
        sb.append('"').append(key).append("\":").append(value);
        return sb;
    }

    public static StringBuilder str(StringBuilder sb, String key, String value) {
        sb.append('"').append(key).append("\":");
        str(sb, value);
        return sb;
    }
}
