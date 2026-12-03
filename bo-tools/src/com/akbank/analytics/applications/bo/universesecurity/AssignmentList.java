package com.akbank.analytics.applications.bo.universesecurity;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Yetki listesi (Excel'den kaydedilmiş CSV veya Excel'den kopyalanıp yapıştırılmış txt).
 *
 * Her satır:  UNIVERSE ; GRUP ; ACCESS_LEVEL
 *   - Ayraç: TAB (Excel'den kopyala-yapıştır) veya ';' (Excel "CSV (noktalı virgülle ayrılmış)").
 *   - UNIVERSE: CMS yolu (/Universes/AKBANK/Satis.unx, AKBANK\Satis, ...), universe CUID'i veya SI_ID'si.
 *   - GRUP / ACCESS_LEVEL: CMC'deki ad, CUID veya SI_ID.
 *   - ACCESS_LEVEL boşsa --access-level ile verilen varsayılan kullanılır.
 *   - Boş satırlar ve '#' ile başlayan satırlar atlanır. İlk satır başlıksa (2. hücrede "grup"/"group") atlanır.
 *   - Aynı (universe, grup, access level) birden fazla yazılmışsa bir kez işlenir.
 * Kodlama: UTF-8 (BOM'lu/BOM'suz) veya Windows-1254 (Excel'in Türkçe ANSI CSV'si) otomatik algılanır.
 */
public final class AssignmentList {

    private static final Locale TR = new Locale("tr", "TR");

    /** Listedeki tek bir atama satırı. */
    public static final class Entry {
        public final int line;
        public final String universe;
        public final String group;
        public final String accessLevel;

        Entry(int line, String universe, String group, String accessLevel) {
            this.line = line;
            this.universe = universe;
            this.group = group;
            this.accessLevel = accessLevel;
        }

        @Override
        public String toString() {
            return "satır " + line + ": " + universe + " | " + group + " | " + accessLevel;
        }
    }

    private final List<Entry> entries;
    private final List<String> invalidLines;
    private final List<String> duplicates;
    private final String charset;

    private AssignmentList(List<Entry> entries, List<String> invalidLines, List<String> duplicates, String charset) {
        this.entries = Collections.unmodifiableList(entries);
        this.invalidLines = Collections.unmodifiableList(invalidLines);
        this.duplicates = Collections.unmodifiableList(duplicates);
        this.charset = charset;
    }

    public static AssignmentList read(Path file, String defaultAccessLevel) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        String[] cs = new String[1];
        String text = decode(bytes, cs);
        AssignmentList l = parse(text, defaultAccessLevel);
        return new AssignmentList(new ArrayList<>(l.entries), new ArrayList<>(l.invalidLines),
                new ArrayList<>(l.duplicates), cs[0]);
    }

    /** UTF-8 BOM varsa UTF-8; geçerli UTF-8 ise UTF-8; değilse Windows-1254 (yoksa ISO-8859-9). */
    static String decode(byte[] bytes, String[] usedCharset) {
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            usedCharset[0] = "UTF-8 (BOM)";
            return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        }
        try {
            String s = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
            usedCharset[0] = "UTF-8";
            return s;
        } catch (CharacterCodingException e) {
            Charset ansi = Charset.isSupported("windows-1254") ? Charset.forName("windows-1254")
                    : Charset.forName("ISO-8859-9");
            usedCharset[0] = ansi.name();
            return new String(bytes, ansi);
        }
    }

    public static AssignmentList parse(String text, String defaultAccessLevel) {
        String def = clean(defaultAccessLevel);
        List<Entry> result = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        List<String> dup = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        boolean firstData = true;

        String[] lines = text.split("\\r?\\n|\\r", -1);
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            if (i == 0 && raw.startsWith("﻿")) raw = raw.substring(1);
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;

            String[] cells = line.indexOf('\t') >= 0 ? line.split("\t", -1) : line.split(";", -1);
            String universe = cells.length > 0 ? clean(cells[0]) : "";
            String group = cells.length > 1 ? clean(cells[1]) : "";
            String level = cells.length > 2 ? clean(cells[2]) : "";

            if (firstData) {
                firstData = false;
                String g = group.toLowerCase(TR);
                if ((g.contains("grup") || g.contains("group")) && universe.indexOf('/') < 0 && universe.indexOf('\\') < 0) {
                    continue;   // başlık satırı
                }
            }
            if (universe.isEmpty() && group.isEmpty() && level.isEmpty()) continue;   // Excel'in boş ';;' satırları

            if (level.isEmpty()) level = def;
            String no = (i + 1) + ": " + line;
            if (universe.isEmpty()) { invalid.add(no + "  (universe boş)"); continue; }
            if (group.isEmpty())    { invalid.add(no + "  (grup boş)"); continue; }
            if (level.isEmpty())    { invalid.add(no + "  (access level boş ve --access-level verilmedi)"); continue; }
            for (int c = 3; c < cells.length; c++) {
                if (!clean(cells[c]).isEmpty()) { invalid.add(no + "  (3'ten fazla dolu kolon)"); universe = null; break; }
            }
            if (universe == null) continue;

            String key = UniverseRef.parse(universe).key() + "\u0000" + group.toLowerCase(TR) + "\u0000" + level.toLowerCase(TR);
            if (!seen.add(key)) {
                dup.add(no);
                continue;
            }
            result.add(new Entry(i + 1, universe, group, level));
        }
        return new AssignmentList(result, invalid, dup, null);
    }

    /** Baştaki/sondaki boşluklar ve Excel'in koyduğu çift tırnaklar temizlenir. */
    static String clean(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            t = t.substring(1, t.length() - 1).replace("\"\"", "\"").trim();
        }
        return t;
    }

    public List<Entry> getEntries()       { return entries; }
    public List<String> getInvalidLines() { return invalidLines; }
    public List<String> getDuplicates()   { return duplicates; }
    public String getCharset()            { return charset; }
}
