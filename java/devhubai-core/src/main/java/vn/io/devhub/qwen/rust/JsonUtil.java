package vn.io.devhub.qwen.rust;

/**
 * Parser JSON phẳng (flat object) tự viết — giữ {@code devhubai-core} <b>không có
 * dependency runtime</b> (phù hợp chạy edge). Chỉ dùng cho stats JSON của Rust core
 * (bảng phẳng, giá trị string/number/bool/null). Không dùng cho JSON lồng sâu.
 */
public final class JsonUtil {

    private JsonUtil() {}

    public static String getString(String json, String key, String fallback) {
        String raw = rawValue(json, key);
        if (raw == null || raw.equals("null")) {
            return fallback;
        }
        if (raw.length() >= 2 && raw.charAt(0) == '"') {
            return unescape(raw.substring(1, raw.length() - 1));
        }
        return raw;
    }

    public static long getLong(String json, String key, long fallback) {
        String raw = rawValue(json, key);
        if (raw == null) {
            return fallback;
        }
        try {
            if (raw.contains(".") || raw.contains("e") || raw.contains("E")) {
                return (long) Double.parseDouble(raw);
            }
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static double getDouble(String json, String key, double fallback) {
        String raw = rawValue(json, key);
        if (raw == null) {
            return fallback;
        }
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static boolean getBool(String json, String key, boolean fallback) {
        String raw = rawValue(json, key);
        if (raw == null) {
            return fallback;
        }
        return raw.equalsIgnoreCase("true");
    }

    /**
     * Tìm {@code "key": <value>} và trả chuỗi giá trị thô (giữ nguyên dấu ngoặc kép
     * với string). Scanner bỏ qua nội dung chuỗi khi dò key để tránh nhầm lẫn.
     */
    static String rawValue(String json, String key) {
        String needle = "\"" + key + "\"";
        int i = 0;
        int n = json.length();
        while (i < n) {
            char c = json.charAt(i);
            if (c == '"') {
                // đọc cả chuỗi để bỏ qua key trông giống needle nằm trong giá trị
                int end = skipString(json, i);
                if (end < 0) {
                    return null;
                }
                if (json.startsWith(needle, i)) {
                    int j = end; // ký tự sau dấu " đóng của key
                    while (j < n && Character.isWhitespace(json.charAt(j))) {
                        j++;
                    }
                    if (j >= n || json.charAt(j) != ':') {
                        i = end;
                        continue;
                    }
                    j++;
                    while (j < n && Character.isWhitespace(json.charAt(j))) {
                        j++;
                    }
                    if (j >= n) {
                        return null;
                    }
                    if (json.charAt(j) == '"') {
                        int vend = skipString(json, j);
                        return vend < 0 ? null : json.substring(j, vend);
                    }
                    int vend = j;
                    while (vend < n) {
                        char vc = json.charAt(vend);
                        if (vc == ',' || vc == '}' || vc == ']') {
                            break;
                        }
                        vend++;
                    }
                    return json.substring(j, vend).trim();
                }
                i = end;
            } else {
                i++;
            }
        }
        return null;
    }

    /** @return vị trí ngay sau dấu \" đóng của chuỗi bắt đầu tại {@code start}, hoặc -1. */
    private static int skipString(String s, int start) {
        int i = start + 1;
        boolean escaped = false;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (escaped) {
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                return i + 1;
            }
            i++;
        }
        return -1;
    }

    private static String unescape(String s) {
        if (s.indexOf('\\') < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(i + 1);
                switch (n) {
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'u' -> {
                        if (i + 5 < s.length()) {
                            sb.append((char) Integer.parseInt(s.substring(i + 2, i + 6), 16));
                            i += 4;
                        }
                    }
                    default -> sb.append(n);
                }
                i++;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
