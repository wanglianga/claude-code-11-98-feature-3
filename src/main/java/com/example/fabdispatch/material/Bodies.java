package com.example.fabdispatch.material;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 特性 3 接口的宽松取参工具：同一语义兼容多种常见字段名（便于脚本 / 不同命名习惯）。
 * 全部为静态纯函数，请求体以 Map 接收。
 */
final class Bodies {

    private Bodies() {
    }

    static String str(Map<String, Object> b, String... keys) {
        if (b == null) {
            return null;
        }
        for (String k : keys) {
            Object v = b.get(k);
            if (v != null && !v.toString().isBlank()) {
                return v.toString().trim();
            }
        }
        return null;
    }

    static Boolean bool(Map<String, Object> b, String... keys) {
        if (b == null) {
            return null;
        }
        for (String k : keys) {
            Object v = b.get(k);
            if (v == null) {
                continue;
            }
            if (v instanceof Boolean bo) {
                return bo;
            }
            String s = v.toString().trim().toLowerCase();
            if (s.equals("true") || s.equals("1") || s.equals("yes")) {
                return true;
            }
            if (s.equals("false") || s.equals("0") || s.equals("no")) {
                return false;
            }
        }
        return null;
    }

    static Integer integer(Map<String, Object> b, String... keys) {
        if (b == null) {
            return null;
        }
        for (String k : keys) {
            Object v = b.get(k);
            if (v == null || v.toString().isBlank()) {
                continue;
            }
            if (v instanceof Number n) {
                return n.intValue();
            }
            try {
                return (int) Double.parseDouble(v.toString().trim());
            } catch (NumberFormatException ignored) {
                // try next alias
            }
        }
        return null;
    }

    /**
     * 取成员标识列表，兼容：
     * waferNos:["W1",...] / waferSeqs:[1,2] / members:["W1", 7, {waferNo:...}] / wafers:[...]
     * / seqList / seqs。统一转成 token 字符串（数字保留数字形态，交由 resolveToken 解析）。
     */
    @SuppressWarnings("unchecked")
    static List<String> tokens(Map<String, Object> b, String... keys) {
        List<String> out = new ArrayList<>();
        if (b == null) {
            return out;
        }
        for (String k : keys) {
            Object v = b.get(k);
            if (v == null) {
                continue;
            }
            if (v instanceof List<?> list) {
                for (Object o : list) {
                    if (o == null) {
                        continue;
                    }
                    if (o instanceof Map<?, ?> m) {
                        Object id = firstPresent(m, "waferNo", "wafer", "no", "barcode", "id", "seq", "seqNo");
                        if (id != null) {
                            out.add(id.toString());
                        }
                    } else {
                        out.add(o.toString().trim());
                    }
                }
                if (!out.isEmpty()) {
                    return out;
                }
            } else if (v instanceof String s && !s.isBlank()) {
                // 逗号分隔
                for (String part : s.split(",")) {
                    if (!part.isBlank()) {
                        out.add(part.trim());
                    }
                }
                if (!out.isEmpty()) {
                    return out;
                }
            }
        }
        return out;
    }

    private static Object firstPresent(Map<?, ?> m, String... keys) {
        for (String k : keys) {
            Object v = m.get(k);
            if (v != null && !v.toString().isBlank()) {
                return v;
            }
        }
        return null;
    }
}
