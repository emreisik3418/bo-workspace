package com.akbank.analytics.applications.bo.universecontext;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Context dökümünün CSV biçimi ve saf yardımcıları (SDK'ya dokunmaz, birim test edilir).
 * UNV tarafı (unv-csharp "contexts" modu) AYNI kolonları ve aynı tablo çıkarma kuralını kullanır,
 * böylece UNV ile dönüştürülmüş UNX karşılaştırılabilir.
 */
public final class ContextRows {

    /** Varsayılan çıktı: her context tek satır. */
    public static final String HEADER =
            "TUR;UNIVERSE_YOL;UNIVERSE_CUID;CONTEXT;CONTEXT_ACIKLAMA;NOT";

    /** --joins çıktısı: her context'teki her join bir satır. */
    public static final String HEADER_JOINS =
            "TUR;UNIVERSE_YOL;UNIVERSE_CUID;CONTEXT;CONTEXT_ACIKLAMA;JOIN_DURUMU;JOIN_IFADESI;KARDINALITE;TABLOLAR;NOT";

    public static final String INCLUDED = "INCLUDED";
    public static final String EXCLUDED = "EXCLUDED";
    public static final String NEUTRAL = "NEUTRAL";

    // TABLO.KOLON, SEMA.TABLO.KOLON ... (tırnaklar önceden temizlenir)
    private static final Pattern DOTTED = Pattern.compile("[A-Za-z_][A-Za-z0-9_$#]*(?:\\s*\\.\\s*[A-Za-z_][A-Za-z0-9_$#]*)+");
    private static final Pattern STRING_LITERAL = Pattern.compile("'(?:[^']|'')*'");

    private ContextRows() { }

    /**
     * Join ifadesindeki tablolar, ifadedeki sırayla ve tekrarsız: "A.X = B.Y" -> [A, B];
     * "SEMA.TABLO.KOLON" -> "SEMA.TABLO". Çift tırnak ve köşeli parantez atılır, 'metin' sabitleri yok sayılır.
     */
    public static List<String> tablesOf(String expression) {
        Set<String> r = new LinkedHashSet<>();
        if (expression == null) return new ArrayList<>(r);
        String e = STRING_LITERAL.matcher(expression).replaceAll(" ")
                .replace("\"", "").replace("[", "").replace("]", "");
        Matcher m = DOTTED.matcher(e);
        while (m.find()) {
            String[] parts = m.group().replaceAll("\\s+", "").split("\\.");
            if (parts.length < 2) continue;
            StringBuilder t = new StringBuilder(parts[0]);
            for (int i = 1; i < parts.length - 1; i++) t.append('.').append(parts[i]);
            r.add(t.toString());
        }
        return new ArrayList<>(r);
    }

    /** Varsayılan çıktıda tek satır (HEADER kolonları). */
    public static String contextLine(String type, String universePath, String universeCuid, String context,
                                     String contextDesc, String note) {
        return cell(type) + ";" + cell(universePath) + ";" + cell(universeCuid) + ";" + cell(context) + ";"
                + cell(clean(contextDesc)) + ";" + cell(clean(note));
    }

    /** --joins çıktısında tek satır (HEADER_JOINS kolonları): ifade ve açıklamadaki satır sonları boşluğa çevrilir. */
    public static String line(String type, String universePath, String universeCuid, String context, String contextDesc,
                              String state, String expression, String cardinality, String note) {
        String expr = clean(expression);
        return cell(type) + ";" + cell(universePath) + ";" + cell(universeCuid) + ";" + cell(context) + ";"
                + cell(clean(contextDesc)) + ";" + cell(state) + ";" + cell(expr) + ";" + cell(cardinality) + ";"
                + cell(expr == null ? null : String.join(", ", tablesOf(expr))) + ";" + cell(clean(note));
    }

    /** SL SDK Cardinality adı (C1_N, CN_1, C1_1, CN_N ...) -> "1-N" biçimi; tanınmazsa olduğu gibi. */
    public static String cardinality(Object c) {
        if (c == null) return null;
        String s = String.valueOf(c).trim().toUpperCase(Locale.ROOT);
        if (s.startsWith("C") && s.indexOf('_') == 2 && s.length() == 4) {
            return s.charAt(1) + "-" + s.charAt(3);
        }
        return String.valueOf(c);
    }

    static String clean(String s) {
        if (s == null) return null;
        String t = s.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').trim();
        return t.isEmpty() ? null : t;
    }

    static String cell(String s) {
        if (s == null) return "";
        if (s.indexOf(';') < 0 && s.indexOf('"') < 0) return s;
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }
}
