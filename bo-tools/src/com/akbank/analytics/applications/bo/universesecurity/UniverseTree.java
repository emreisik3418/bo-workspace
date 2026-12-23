package com.akbank.analytics.applications.bo.universesecurity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * CMS'teki universe klasörleri ve universe'ler (UNX: SI_KIND='DSL.Universe', UNV: SI_KIND='Universe'):
 * yolları bellekte kurar, yol / CUID / SI_ID ile arama yapar.
 * Kök klasör SI_ID = 95 ("Universes"). Köke ulaşmayan (başka ağaçtaki) nesneler yok sayılır.
 */
public final class UniverseTree {

    public static final int ROOT_ID = 95;
    private static final int MAX_DEPTH = 64;

    public static final class Node {
        public final int id;
        public final int parentId;
        public final String name;
        public final String cuid;
        public final boolean universe;
        public final boolean unv;

        Node(int id, int parentId, String name, String cuid, boolean universe, boolean unv) {
            this.id = id;
            this.parentId = parentId;
            this.name = name;
            this.cuid = cuid;
            this.universe = universe;
            this.unv = unv;
        }

        public String type() { return universe ? (unv ? "UNV" : "UNX") : "Folder"; }
    }

    private final Map<Integer, Node> nodes = new HashMap<>();
    private Map<String, List<Node>> byPath;        // uzantısız yol, tam eşleşme
    private Map<String, List<Node>> byPathUpper;   // uzantısız yol, büyük/küçük harf duyarsız
    private Map<String, Node> byCuid;

    public void addFolder(int id, int parentId, String name) {
        nodes.put(id, new Node(id, parentId, name, null, false, false));
    }

    /** UNX universe. */
    public void addUniverse(int id, int parentId, String name, String cuid) {
        addUniverse(id, parentId, name, cuid, false);
    }

    public void addUniverse(int id, int parentId, String name, String cuid, boolean unv) {
        nodes.put(id, new Node(id, parentId, name, cuid, true, unv));
    }

    public Node get(int id) { return nodes.get(id); }

    /** Tüm klasörler ve universe'ler (sırasız). */
    public List<Node> all() { return new ArrayList<>(nodes.values()); }

    /** "/Universes/AKBANK/Satis.unx" (UNV ise .unv; adlar kırpılmış); köke ulaşamazsa null. */
    public String pathOf(int id) {
        return buildPath(id, false);
    }

    /**
     * CMS'teki adlar KIRPILMADAN kurulan yol (retrieveUniverse için): klasör / universe adında baş-son boşluk
     * varsa pathOf'tan farklıdır. Köke ulaşamazsa null.
     */
    public String cmsPathOf(int id) {
        return buildPath(id, true);
    }

    /**
     * Yolu üst klasörlere çıkarak kurar. Durma noktası: SI_ID 95 ya da "Universes" adlı klasör
     * (bazı ortamlarda kök, 95'in altında ayrı bir "Universes" klasör nesnesi; yola eklenmez,
     * yoksa "/Universes/Universes/..." olur ve retrieveUniverse "not found in the repository" verir).
     */
    private String buildPath(int id, boolean raw) {
        Node cur = nodes.get(id);
        if (cur == null) return null;
        List<String> parts = new ArrayList<>();
        int depth = 0;
        while (true) {
            if (!cur.universe && isUniversesRoot(cur.name)) break;
            String name = cur.name == null ? "" : (raw ? cur.name : cur.name.trim());
            if (cur.universe) name = raw ? rawFileName(name, cur.unv) : UniverseRef.fileName(name, cur.unv);
            parts.add(name);
            int parent = cur.parentId;
            if (parent == ROOT_ID) break;
            Node p = nodes.get(parent);
            if (p == null || p.universe || ++depth > MAX_DEPTH) return null;
            cur = p;
        }
        StringBuilder sb = new StringBuilder(UniverseRef.ROOT);
        for (int i = parts.size() - 1; i >= 0; i--) sb.append('/').append(parts.get(i));
        return sb.toString();
    }

    private static boolean isUniversesRoot(String name) {
        return name != null && name.trim().equalsIgnoreCase("Universes");
    }

    private static String rawFileName(String name, boolean unv) {
        return UniverseRef.extensionOf(name) == null ? name + (unv ? ".unv" : ".unx") : name;
    }

    private void index() {
        if (byPath != null) return;
        byPath = new HashMap<>();
        byPathUpper = new HashMap<>();
        byCuid = new HashMap<>();
        for (Node n : nodes.values()) {
            if (!n.universe) continue;
            String p = pathOf(n.id);
            if (p == null) continue;
            String k = UniverseRef.stripExtension(p);
            put(byPath, k, n);
            put(byPathUpper, k.toUpperCase(Locale.ROOT), n);
            if (n.cuid != null) byCuid.put(n.cuid, n);
        }
    }

    private static void put(Map<String, List<Node>> m, String k, Node n) {
        List<Node> l = m.get(k);
        if (l == null) m.put(k, l = new ArrayList<>());
        l.add(n);
    }

    /**
     * Listedeki değere karşılık gelen universe'ler: önce tam yol, yoksa büyük/küçük harf duyarsız yol.
     * Yolda uzantı yazılmışsa (.unx / .unv) sadece o türdekiler döner.
     * Boş liste = bulunamadı; birden fazla = belirsiz (aynı yolda iki universe, örn. aynı adla UNV + UNX).
     */
    public List<Node> find(UniverseRef ref) {
        index();
        List<Node> r = new ArrayList<>();
        if (ref.isSiId()) {
            try {
                Node n = nodes.get(Integer.parseInt(ref.getValue()));
                if (n != null && n.universe && pathOf(n.id) != null) r.add(n);
            } catch (NumberFormatException ignored) { }
            return r;
        }
        if (ref.isCuid()) {
            Node n = byCuid.get(ref.getValue());
            if (n != null) r.add(n);
            return r;
        }
        String ext = UniverseRef.extensionOf(ref.getValue());
        String k = UniverseRef.stripExtension(ref.getValue());
        List<Node> cand = filter(byPath.get(k), ext);
        if (cand.isEmpty()) cand = filter(byPathUpper.get(k.toUpperCase(Locale.ROOT)), ext);
        Set<Integer> ids = new HashSet<>();
        for (Node n : cand) if (ids.add(n.id)) r.add(n);
        return r;
    }

    private static List<Node> filter(List<Node> l, String ext) {
        List<Node> r = new ArrayList<>();
        if (l == null) return r;
        for (Node n : l) {
            if (ext == null || ("unv".equals(ext) == n.unv)) r.add(n);
        }
        return r;
    }

    /** CMS'ten gelen tüm universe'ler (köke bağlı olsun olmasın). */
    public int rawUniverseCount() {
        int c = 0;
        for (Node n : nodes.values()) if (n.universe) c++;
        return c;
    }

    public int rawCount(boolean unv) {
        int c = 0;
        for (Node n : nodes.values()) if (n.universe && n.unv == unv) c++;
        return c;
    }

    public int folderCount() {
        return nodes.size() - rawUniverseCount();
    }

    public int universeCount() {
        index();
        int c = 0;
        for (List<Node> l : byPath.values()) c += l.size();
        return c;
    }
}
