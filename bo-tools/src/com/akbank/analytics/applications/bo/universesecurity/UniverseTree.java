package com.akbank.analytics.applications.bo.universesecurity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * CMS'teki universe klasörleri ve UNX universe'leri: yolları bellekte kurar, yol/CUID ile arama yapar.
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

        Node(int id, int parentId, String name, String cuid, boolean universe) {
            this.id = id;
            this.parentId = parentId;
            this.name = name;
            this.cuid = cuid;
            this.universe = universe;
        }
    }

    private final Map<Integer, Node> nodes = new HashMap<>();
    private Map<String, List<Node>> byPath;        // tam eşleşme
    private Map<String, List<Node>> byPathUpper;   // büyük/küçük harf duyarsız
    private Map<String, Node> byCuid;

    public void addFolder(int id, int parentId, String name) {
        nodes.put(id, new Node(id, parentId, name, null, false));
    }

    public void addUniverse(int id, int parentId, String name, String cuid) {
        nodes.put(id, new Node(id, parentId, name, cuid, true));
    }

    /** "/Universes/AKBANK/Satis.unx"; köke ulaşamazsa null. */
    public String pathOf(int id) {
        Node n = nodes.get(id);
        if (n == null) return null;
        List<String> parts = new ArrayList<>();
        parts.add(n.universe ? UniverseRef.fileName(n.name) : n.name);
        int parent = n.parentId;
        int depth = 0;
        while (parent != ROOT_ID) {
            Node p = nodes.get(parent);
            if (p == null || p.universe || ++depth > MAX_DEPTH) return null;
            parts.add(p.name);
            parent = p.parentId;
        }
        StringBuilder sb = new StringBuilder(UniverseRef.ROOT);
        for (int i = parts.size() - 1; i >= 0; i--) sb.append('/').append(parts.get(i).trim());
        return sb.toString();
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
            put(byPath, p, n);
            put(byPathUpper, p.toUpperCase(Locale.ROOT), n);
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
     * Boş liste = bulunamadı; birden fazla = belirsiz (aynı yolda iki universe).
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
        List<Node> exact = byPath.get(ref.getValue());
        if (exact != null) return new ArrayList<>(exact);
        List<Node> ci = byPathUpper.get(ref.getValue().toUpperCase(Locale.ROOT));
        if (ci != null) {
            Set<Integer> ids = new HashSet<>();
            for (Node n : ci) if (ids.add(n.id)) r.add(n);
        }
        return r;
    }

    /** CMS'ten gelen tüm UNX universe'ler (köke bağlı olsun olmasın). */
    public int rawUniverseCount() {
        int c = 0;
        for (Node n : nodes.values()) if (n.universe) c++;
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
