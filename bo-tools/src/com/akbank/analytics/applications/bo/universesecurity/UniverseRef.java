package com.akbank.analytics.applications.bo.universesecurity;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Listedeki universe değeri: CMS yolu veya CUID.
 *
 * Yol biçimleri (hepsi aynı universe'ü gösterir):
 *   /Universes/AKBANK/Satis.unx   Universes/AKBANK/Satis.unx   AKBANK/Satis.unx
 *   AKBANK\Satis.unx              AKBANK/Satis
 * Normal biçim: "/Universes/AKBANK/Satis.unx" ("Universes" bir kez, sonda .unx).
 * İçinde / veya \ olmayan, .unx ile bitmeyen ve CUID biçimine uyan değer CUID kabul edilir;
 * uymuyorsa kök klasördeki universe'ün adı sayılır.
 */
public final class UniverseRef {

    public static final String ROOT = "/Universes";
    private static final Pattern CUID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.\\-]{9,63}");

    private final boolean cuid;
    private final String value;   // CUID veya normal yol

    private UniverseRef(boolean cuid, String value) {
        this.cuid = cuid;
        this.value = value;
    }

    public static UniverseRef parse(String text) {
        String t = text == null ? "" : text.trim();
        boolean hasSlash = t.indexOf('/') >= 0 || t.indexOf('\\') >= 0;
        boolean endsUnx = t.toLowerCase(Locale.ROOT).endsWith(".unx");
        if (!hasSlash && !endsUnx && CUID.matcher(t).matches()) {
            return new UniverseRef(true, t);
        }
        return new UniverseRef(false, normalizePath(t));
    }

    /** "AKBANK\\Satis" -> "/Universes/AKBANK/Satis.unx" */
    public static String normalizePath(String text) {
        String[] parts = text.replace('\\', '/').split("/");
        StringBuilder sb = new StringBuilder(ROOT);
        boolean first = true;
        for (String p : parts) {
            String s = p.trim();
            if (s.isEmpty()) continue;
            if (first && s.equalsIgnoreCase("Universes")) { first = false; continue; }
            first = false;
            sb.append('/').append(s);
        }
        String r = sb.toString();
        if (r.equals(ROOT)) return r;   // boş değer: hiçbir universe ile eşleşmez
        if (!r.toLowerCase(Locale.ROOT).endsWith(".unx")) r += ".unx";
        return r;
    }

    /** Ad .unx ile bitmiyorsa ekler (CMS'te SI_NAME genelde uzantısızdır). */
    public static String fileName(String siName) {
        String n = siName == null ? "" : siName.trim();
        return n.toLowerCase(Locale.ROOT).endsWith(".unx") ? n : n + ".unx";
    }

    public boolean isCuid()  { return cuid; }
    public String getValue() { return value; }

    /** Tekrar kontrolü için büyük/küçük harf duyarsız anahtar. */
    public String key() {
        return (cuid ? "C:" + value : "P:" + value.toUpperCase(Locale.ROOT));
    }

    @Override
    public String toString() { return value; }
}
