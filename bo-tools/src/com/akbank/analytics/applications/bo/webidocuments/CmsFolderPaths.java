package com.akbank.analytics.applications.bo.webidocuments;

import java.util.HashMap;
import java.util.Map;

/**
 * Klasör ID -> yol. Klasör türleri: Folder (Public ve kişisel alt klasörler), FavoritesFolder (kullanıcının kişisel
 * klasör kökü, adı = kullanıcı), Inbox (kullanıcının gelen kutusu, adı = kullanıcı).
 * Yol biçimleri (rapor adı dahil değil, başta "/" yok):
 *   Public Folders/AKBANK/Risk        zincir SI_ID 23'e ya da SI_PARENTID 0'a ulaşır (bu CMS'te üst klasörler 0 geliyor)
 *   User Folders/38577/Analiz         zincir bir FavoritesFolder'a ulaşır (sadece kapsam "all" iken)
 *   User 38577's Inbox                Inbox (eski uygulamayla aynı biçim; sadece kapsam "all" iken)
 * Kapsam dışı / zinciri kopuk / adı "~" ile başlayan sistem klasörü (ör. ~WebIntelligence) altındaki raporlar için null.
 */
final class CmsFolderPaths {

    static final int PUBLIC_ROOT_ID = 23;
    static final int TOP_PARENT_ID = 0;
    static final String PUBLIC_ROOT_NAME = "Public Folders";
    static final String USER_FOLDERS_NAME = "User Folders";
    static final String KIND_FAVORITES = "FavoritesFolder";
    static final String KIND_INBOX = "Inbox";
    private static final int MAX_DEPTH = 100;

    private final boolean includePersonal;   // kişisel klasörler + Inbox da kapsamda mı
    private final boolean includeTemp;       // "~" ile başlayan sistem klasörleri (otomatik kayıt vb.) dahil mi

    private final Map<Integer, String> names = new HashMap<>();
    private final Map<Integer, Integer> parents = new HashMap<>();
    private final Map<Integer, String> kinds = new HashMap<>();
    private final Map<Integer, String> cache = new HashMap<>();

    /** Sadece Public Folders (eski davranış). */
    CmsFolderPaths() {
        this(false, false);
    }

    CmsFolderPaths(boolean includePersonal, boolean includeTemp) {
        this.includePersonal = includePersonal;
        this.includeTemp = includeTemp;
    }

    void add(int id, String name, int parentId) {
        add(id, name, parentId, "Folder");
    }

    void add(int id, String name, int parentId, String kind) {
        names.put(id, name);
        parents.put(id, parentId);
        kinds.put(id, kind);
    }

    int size() { return names.size(); }

    boolean contains(int folderId) { return names.containsKey(folderId); }

    /** Klasörün yolu; kapsam dışıysa null. */
    String pathOf(int folderId) {
        if (cache.containsKey(folderId)) return cache.get(folderId);
        String result = build(folderId);
        cache.put(folderId, result);
        return result;
    }

    /** Teşhis: klasör zinciri, ör. "5012(Risk) -> 4100(AKBANK) -> 23(Public)" ya da "... -> 18(listede yok)". */
    String trace(int folderId) {
        StringBuilder sb = new StringBuilder();
        Integer current = folderId;
        for (int depth = 0; depth < MAX_DEPTH && current != null; depth++) {
            if (sb.length() > 0) sb.append(" -> ");
            if (current == PUBLIC_ROOT_ID || current == TOP_PARENT_ID) {
                return sb.append(current).append("(Public)").toString();
            }
            String name = names.get(current);
            if (name == null) return sb.append(current).append("(listede yok)").toString();
            String kind = kinds.get(current);
            sb.append(current).append('(').append(name)
                    .append("Folder".equals(kind) ? "" : " " + kind).append(')');
            if (KIND_FAVORITES.equals(kind) || KIND_INBOX.equals(kind)) return sb.toString();
            current = parents.get(current);
        }
        return sb.append(" ...").toString();
    }

    private String build(int folderId) {
        StringBuilder sb = new StringBuilder();
        int current = folderId;
        for (int depth = 0; depth < MAX_DEPTH; depth++) {
            if (current == PUBLIC_ROOT_ID || current == TOP_PARENT_ID) {
                return PUBLIC_ROOT_NAME + sb;
            }
            String name = names.get(current);
            if (name == null) return null;                       // zincir kopuk
            if (!includeTemp && name.startsWith("~")) return null; // sistem klasörü (~WebIntelligence vb.)
            String kind = kinds.get(current);
            if (KIND_FAVORITES.equals(kind)) {
                return includePersonal ? USER_FOLDERS_NAME + "/" + name + sb : null;
            }
            if (KIND_INBOX.equals(kind)) {
                return includePersonal ? "User " + name + "'s Inbox" + sb : null;
            }
            sb.insert(0, "/" + name);
            current = parents.get(current);
        }
        return null;                                              // döngü / çok derin
    }
}
