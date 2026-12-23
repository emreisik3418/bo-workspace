package com.akbank.analytics.applications.bo.universesecurity;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Listedeki universe değeri: CMS yolu, CUID veya SI_ID.
 *
 * Yol biçimleri (hepsi aynı universe'ü gösterir):
 *   /Universes/AKBANK/Satis.unx   Universes/AKBANK/Satis.unx   AKBANK/Satis.unx   AKBANK\Satis.unx
 * Uzantı: .unx -> sadece UNX, .unv -> sadece UNV, uzantısız -> ikisinden hangisi varsa
 * (aynı klasörde aynı adla hem UNV hem UNX varsa belirsiz sayılır; uzantı yazılmalı).
 * Normal biçim: "/Universes/AKBANK/Satis.unx" ("Universes" bir kez, uzantı yazıldıysa korunur).
 * Sadece rakamdan oluşan değer (en fazla 10 hane) SI_ID kabul edilir.
 * İçinde / veya \ olmayan, .unx / .unv ile bitmeyen ve CUID biçimine uyan değer CUID kabul edilir;
 * uymuyorsa kök klasördeki universe'ün adı sayılır.
 */
public final class UniverseRef {

    public static final String ROOT = "/Universes";
    private static final Pattern CUID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.\\-]{9,63}");

    private static final Pattern SI_ID = Pattern.compile("\\d{1,10}");

    private final boolean cuid;
    private final boolean siId;
    private final String value;   // CUID, SI_ID veya normal yol

    private UniverseRef(boolean cuid, boolean siId, String value) {
        this.cuid = cuid;
        this.siId = siId;
        this.value = value;
    }

    public static UniverseRef parse(String text) {
        String t = text == null ? "" : text.trim();
        boolean hasSlash = t.indexOf('/') >= 0 || t.indexOf('\\') >= 0;
        boolean endsUnx = extensionOf(t) != null;   // .unx veya .unv
        if (SI_ID.matcher(t).matches()) {
            return new UniverseRef(false, true, t);
        }
        if (!hasSlash && !endsUnx && CUID.matcher(t).matches()) {
            return new UniverseRef(true, false, t);
        }
        return new UniverseRef(false, false, normalizePath(t));
    }

    /** "AKBANK\\Satis.UNX" -> "/Universes/AKBANK/Satis.UNX"; uzantı yoksa eklenmez. */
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
        return sb.toString();   // sadece ROOT kalırsa hiçbir universe ile eşleşmez
    }

    /**
     * Klasör filtresi parçaları: "/Universes/AKBANK\\UNX_ODS" -> [AKBANK, UNX_ODS] (baştaki "Universes" atılır).
     * Boş / sadece kök ise null (filtre yok).
     */
    public static java.util.List<String> folderSegments(String text) {
        if (text == null) return null;
        java.util.List<String> r = new java.util.ArrayList<>();
        for (String p : text.replace('\\', '/').split("/")) {
            String s = p.trim();
            if (s.isEmpty()) continue;
            if (r.isEmpty() && s.equalsIgnoreCase("Universes")) continue;
            r.add(s);
        }
        return r.isEmpty() ? null : r;
    }

    /**
     * Universe yolu ("/Universes/A/B/x.unx") filtre klasörünün içinde mi (alt klasörler dahil)?
     * anywhere=false: filtre kökten başlar (A/B); true: klasör ağacının herhangi bir yerinde ardışık parçalar
     * olarak geçebilir ("B" -> /Universes/A/B/... da eşleşir). Büyük/küçük harf duyarsız.
     */
    public static boolean inFolder(String universePath, java.util.List<String> segs, boolean anywhere) {
        if (segs == null) return true;
        if (universePath == null) return false;
        String[] all = universePath.split("/");
        java.util.List<String> folders = new java.util.ArrayList<>();
        for (int i = 0; i < all.length - 1; i++) {   // son parça universe dosyası
            String s = all[i].trim();
            if (s.isEmpty()) continue;
            if (folders.isEmpty() && s.equalsIgnoreCase("Universes")) continue;
            folders.add(s.toUpperCase(Locale.ROOT));
        }
        int last = anywhere ? folders.size() - segs.size() : 0;
        for (int start = 0; start <= last; start++) {
            boolean ok = start + segs.size() <= folders.size();
            for (int k = 0; ok && k < segs.size(); k++) {
                ok = folders.get(start + k).equals(segs.get(k).trim().toUpperCase(Locale.ROOT));
            }
            if (ok) return true;
        }
        return false;
    }

    /** "unx", "unv" veya null (uzantı yok). */
    public static String extensionOf(String path) {
        String l = path == null ? "" : path.trim().toLowerCase(Locale.ROOT);
        if (l.endsWith(".unx")) return "unx";
        if (l.endsWith(".unv")) return "unv";
        return null;
    }

    /** Sondaki .unx / .unv atılmış yol (eşleştirme anahtarı). */
    public static String stripExtension(String path) {
        return extensionOf(path) == null ? path : path.trim().substring(0, path.trim().length() - 4);
    }

    /** CMS'teki ada türüne göre uzantı ekler (SI_NAME genelde uzantısızdır). */
    public static String fileName(String siName, boolean unv) {
        String n = siName == null ? "" : siName.trim();
        String ext = extensionOf(n);
        if (ext != null) return n;
        return n + (unv ? ".unv" : ".unx");
    }

    public boolean isCuid()  { return cuid; }
    public boolean isSiId()  { return siId; }
    public String getValue() { return value; }

    /** Tekrar kontrolü için büyük/küçük harf duyarsız anahtar. */
    public String key() {
        if (siId) return "I:" + Long.parseLong(value);
        return (cuid ? "C:" + value : "P:" + value.toUpperCase(Locale.ROOT));
    }

    @Override
    public String toString() { return value; }
}
