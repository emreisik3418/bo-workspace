package com.akbank.analytics.applications.bo.universesecurity;

import com.akbank.analytics.applications.bo.app.RunLog;
import com.akbank.analytics.applications.bo.common.BoLogon;
import com.akbank.analytics.applications.bo.config.AppConfig;
import com.akbank.analytics.applications.bo.credential.SboxCredentialProvider;
import com.akbank.analytics.applications.bo.model.BoEnvironment;
import com.akbank.analytics.applications.bo.model.Credential;
import com.akbank.analytics.applications.bo.sdk.BoSession;
import com.crystaldecisions.sdk.exception.SDKException;
import com.crystaldecisions.sdk.occa.infostore.IInfoObject;
import com.crystaldecisions.sdk.occa.infostore.IInfoObjects;
import com.crystaldecisions.sdk.occa.infostore.IInfoStore;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Listedeki universe'lere (UNX ve UNV) CMC > User Security karşılığı yetki verir:
 * her satırdaki grubu universe'e principal olarak ekler ve hazır access level'ı atar.
 *
 * Kullanım:
 *   UniverseSecurityApp <credentials.json> <liste.csv|txt> [--env HOST:6400] [--access-level Ad] [--apply]
 *
 *   liste           : her satır  UNIVERSE ; GRUP ; ACCESS_LEVEL  (TAB da olur). Ayrıntı: AssignmentList.
 *   --env           : credentials.json'da birden fazla ortam varsa hangisi (prod CMS)
 *   --access-level  : listede ACCESS_LEVEL kolonu boş olan satırlar için varsayılan
 *   --apply         : verilmezse DRY-RUN — CMS'te HİÇBİR ŞEY değişmez, sadece rapor yazılır
 *
 * Kurallar:
 *   - Sadece ekler. Mevcut principal'lar, access level'lar, advanced rights ve inheritance olduğu gibi kalır.
 *   - Grup universe'te aynı access level ile zaten varsa dokunulmaz (ALREADY_ASSIGNED). Tekrar çalıştırmak güvenlidir.
 *   - Grup ve access level: SI_ID (rakam), CUID veya ad olarak yazılabilir. Ad önce birebir, yoksa büyük/küçük harf
 *     duyarsız aranır; bulunamazsa satır atlanır. Raporda CMS'teki gerçek ad da yazılır (GRUP_CMS_AD / ACCESS_LEVEL_CMS_AD).
 *   - Çalıştırmadan önce hedef universe'lerin mevcut explicit yetkileri yedek CSV'ye yazılır.
 *   - --apply sonrası universe'ler CMS'ten tekrar okunup atamanın görüldüğü doğrulanır.
 *   - Bir universe'te hata olursa o universe atlanır, diğerlerine devam edilir.
 *
 * Çıkış kodu: 0 = başarılı, 1 = kısmi (bulunamayan / hata / doğrulanamayan var), 2 = hata.
 */
public final class UniverseSecurityApp {

    private static final int BATCH_SIZE = 100;
    private static final Locale TR = new Locale("tr", "TR");

    private static final String USAGE =
            "Kullanım: UniverseSecurityApp <credentials.json> <liste.csv|txt> [--env HOST:6400] [--access-level Ad] [--apply]";

    // Durumlar
    static final String S_ADD = "ADD";                                // dry-run: eklenecek
    static final String S_ALREADY = "ALREADY_ASSIGNED";               // grup bu access level ile zaten var
    static final String S_UNIVERSE_NOT_FOUND = "UNIVERSE_NOT_FOUND";
    static final String S_UNIVERSE_AMBIGUOUS = "UNIVERSE_AMBIGUOUS";  // aynı yolda birden fazla universe
    static final String S_GROUP_NOT_FOUND = "GROUP_NOT_FOUND";
    static final String S_GROUP_AMBIGUOUS = "GROUP_AMBIGUOUS";        // aynı adda birden fazla grup
    static final String S_LEVEL_NOT_FOUND = "ACCESS_LEVEL_NOT_FOUND";
    static final String S_LEVEL_AMBIGUOUS = "ACCESS_LEVEL_AMBIGUOUS";
    static final String S_INVALID = "INVALID_LINE";
    static final String S_DUPLICATE = "DUPLICATE";                    // başka satırla aynı universe + grup + access level
    static final String S_READ_FAILED = "READ_FAILED";                // universe güvenlik bilgisi okunamadı
    static final String S_ADDED = "ADDED";                            // apply: kaydedildi ve doğrulandı
    static final String S_FAILED = "FAILED";                          // apply: kaydedilemedi
    static final String S_VERIFY_FAILED = "VERIFY_FAILED";            // apply: kaydedildi ama tekrar okununca yok

    public static void main(String[] args) {
        int exitCode;
        RunLog log = null;
        try {
            Path base = Paths.get(System.getProperty("user.dir"));
            log = RunLog.open(base.resolve("logs"), "universe_security");
            exitCode = run(args, base, log);
        } catch (Throwable t) {
            if (log != null) log.error("Beklenmeyen hata, uygulama durduruldu", t);
            else t.printStackTrace();
            exitCode = 2;
        } finally {
            if (log != null) log.close();
        }
        System.exit(exitCode);   // BO SDK'nın arka plan thread'leri JVM'i açık tutmasın
    }

    private static int run(String[] args, Path base, RunLog log) throws Exception {
        // ---- Parametreler
        List<String> positional = new ArrayList<>();
        String envArg = null;
        String defaultLevel = null;
        boolean apply = false;
        for (int i = 0; i < args.length; i++) {
            if ("--apply".equalsIgnoreCase(args[i])) apply = true;
            else if ("--env".equalsIgnoreCase(args[i]) && i + 1 < args.length) envArg = args[++i];
            else if ("--access-level".equalsIgnoreCase(args[i]) && i + 1 < args.length) defaultLevel = args[++i].trim();
            else positional.add(args[i]);
        }
        if (positional.size() != 2) {
            log.error(USAGE);
            log.error("2 parametre bekleniyordu, " + positional.size() + " geldi. Boşluk içeren değerleri \"tırnak\" içine alın:");
            for (int i = 0; i < positional.size(); i++) log.error("  [" + (i + 1) + "] " + positional.get(i));
            return 2;
        }
        Path listFile = Paths.get(positional.get(1));
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());

        log.info("Başladı. Mod: " + (apply ? "APPLY (yetkiler eklenecek)" : "DRY-RUN (hiçbir şey değiştirilmeyecek)"));
        if (defaultLevel != null) log.info("Varsayılan access level: " + defaultLevel);
        log.info("Log: " + log.getPath());

        // ---- 1) Liste (önce bu: boş/hatalıysa BO'ya hiç bağlanmayalım)
        AssignmentList list = AssignmentList.read(listFile, defaultLevel);
        log.info("Liste: " + listFile.toAbsolutePath() + " (" + list.getCharset() + ")  ->  "
                + list.getEntries().size() + " atama"
                + (list.getDuplicates().isEmpty() ? "" : ", " + list.getDuplicates().size() + " tekrar (bir kez işlenecek)")
                + (list.getInvalidLines().isEmpty() ? "" : ", " + list.getInvalidLines().size() + " geçersiz satır"));
        for (String bad : list.getInvalidLines()) log.warn("Geçersiz satır atlandı -> " + bad);
        if (list.getEntries().isEmpty()) {
            log.error("Listede işlenecek satır yok. CMS'e bağlanılmadı.");
            return 2;
        }

        AppConfig config = AppConfig.load(Paths.get(positional.get(0)));
        BoEnvironment env = BoLogon.pickEnvironment(config, envArg);
        if (env == null) {
            log.error("Ortam seçilemedi. credentials.json'daki ortamlar: " + BoLogon.cmsList(config) + ". --env ile belirtin.");
            return 2;
        }
        SboxCredentialProvider sbox = new SboxCredentialProvider(
                config.getSboxEndpoint(), config.getSboxUsername(), config.getSboxPassword());
        String cms = env.getCms();
        Credential boCredential = sbox.get(env.getSbox());
        Path planCsv = base.resolve("reports").resolve("universe_security_" + stamp + ".csv");
        Path backupCsv = base.resolve("reports").resolve("universe_security_backup_" + stamp + ".csv");

        try (BoSession session = BoLogon.logonWithRetry(cms, boCredential, log)) {
            IInfoStore store = session.getInfoStore();
            log.info("[" + cms + "] Bağlanıldı.");

            // ---- 2) CMS'ten gruplar, access level'lar, universe ağacı
            NameIndex groups = loadNames(store, "SELECT TOP 200000 SI_ID, SI_NAME, SI_CUID FROM CI_SYSTEMOBJECTS WHERE SI_KIND='UserGroup'");
            NameIndex levels = loadNames(store, "SELECT TOP 20000 SI_ID, SI_NAME, SI_CUID FROM CI_SYSTEMOBJECTS WHERE SI_KIND='CustomRole'");
            UniverseTree tree = loadTree(store);
            log.info("CMS: " + groups.size() + " grup, " + levels.size() + " access level, "
                    + tree.folderCount() + " klasör, " + tree.rawCount(false) + " UNX + " + tree.rawCount(true) + " UNV universe ("
                    + tree.universeCount() + " tanesi Universes köküne bağlı).");
            if (tree.rawUniverseCount() == 0) {
                log.warn("CMS'te hiç universe görülmedi: bağlanan kullanıcının universe'leri görme yetkisi olmayabilir. "
                        + "CUID / SI_ID satırları yine de tek tek aranacak.");
            }

            // ---- 3) Satırları çöz
            List<Row> rows = new ArrayList<>();
            Map<Integer, List<Row>> byUniverse = new LinkedHashMap<>();
            Map<String, Integer> resolved = new HashMap<>();   // universe|grup|level -> ilk satır
            for (AssignmentList.Entry e : list.getEntries()) {
                Row r = new Row(e);
                rows.add(r);
                UniverseRef ref = UniverseRef.parse(e.universe);
                List<UniverseTree.Node> u = tree.find(ref);
                if (u.isEmpty() && (ref.isCuid() || ref.isSiId())) {
                    // Ağaçta yoksa CUID / SI_ID ile doğrudan ara; universe değilse ne olduğunu rapora yaz
                    Direct d = lookupDirect(store, ref);
                    if (d != null && ("DSL.Universe".equals(d.kind) || "Universe".equals(d.kind))) {
                        r.universeId = d.id;
                        r.universeCuid = d.cuid;
                        String p = tree.pathOf(d.id);
                        r.universePath = p != null ? p : d.name + " (yol kurulamadı, SI_PARENTID=" + d.parentId + ")";
                    } else {
                        r.status = S_UNIVERSE_NOT_FOUND;
                        r.note = d == null ? "CMS'te bu " + (ref.isCuid() ? "CUID" : "SI_ID") + " ile hiçbir nesne yok "
                                + "(başka ortama ait olabilir ya da kullanıcının görme yetkisi yok)"
                                : "bu " + (ref.isCuid() ? "CUID" : "SI_ID") + " bir universe değil: " + d.table + " / "
                                + d.kind + " / " + d.name + " (SI_ID " + d.id + ")";
                        log.warn("[satır " + e.line + "] " + e.universe + " -> " + r.note);
                        continue;
                    }
                } else if (u.isEmpty()) { r.status = S_UNIVERSE_NOT_FOUND; continue; }
                if (u.size() > 1) {
                    r.status = S_UNIVERSE_AMBIGUOUS;
                    r.note = u.size() + " universe: " + ids(u) + " (yola .unx / .unv ekleyin ya da CUID kullanın)";
                    continue;
                }
                if (!u.isEmpty()) {
                    r.universeId = u.get(0).id;
                    r.universeCuid = u.get(0).cuid;
                    r.universePath = tree.pathOf(r.universeId);
                }

                List<Integer> g = groups.find(e.group);
                if (g.isEmpty()) { r.status = S_GROUP_NOT_FOUND; continue; }
                if (g.size() > 1) { r.status = S_GROUP_AMBIGUOUS; r.note = "SI_ID: " + g; continue; }
                r.groupId = g.get(0);
                r.groupName = groups.name(r.groupId);

                List<Integer> l = levels.find(e.accessLevel);
                if (l.isEmpty()) { r.status = S_LEVEL_NOT_FOUND; continue; }
                if (l.size() > 1) { r.status = S_LEVEL_AMBIGUOUS; r.note = "SI_ID: " + l; continue; }
                r.levelId = l.get(0);
                r.levelName = levels.name(r.levelId);

                Integer first = resolved.get(r.universeId + "|" + r.groupId + "|" + r.levelId);
                if (first != null) { r.status = S_DUPLICATE; r.note = "satır " + first + " ile aynı atama"; continue; }
                resolved.put(r.universeId + "|" + r.groupId + "|" + r.levelId, e.line);

                List<Row> lr = byUniverse.get(r.universeId);
                if (lr == null) byUniverse.put(r.universeId, lr = new ArrayList<>());
                lr.add(r);
            }
            for (String bad : list.getInvalidLines()) {
                Row r = new Row(null);
                r.status = S_INVALID;
                r.note = "satır " + bad;
                rows.add(r);
            }

            // ---- 4) Universe'lerin mevcut yetkileri: plan + yedek
            Map<Integer, Map<Integer, List<Integer>>> current = new LinkedHashMap<>();
            int read = 0;
            for (Map.Entry<Integer, List<Row>> u : byUniverse.entrySet()) {
                try {
                    IInfoObject o = queryOne(store, u.getKey());
                    if (o == null) throw new IllegalStateException("SI_ID ile tekrar okunamadı");
                    Map<Integer, List<Integer>> explicit = SecurityOps.explicitAccessLevels(o);
                    current.put(u.getKey(), explicit);
                    for (Row r : u.getValue()) {
                        if (SecurityOps.hasAccessLevel(explicit, r.groupId, r.levelId)) {
                            r.status = S_ALREADY;
                        } else {
                            r.status = S_ADD;
                            List<Integer> other = explicit.get(r.groupId);
                            if (other != null && !other.isEmpty()) {
                                r.note = "grubun bu universe'te başka access level'ı var: " + levels.names(other);
                            }
                        }
                    }
                } catch (Exception ex) {
                    for (Row r : u.getValue()) { r.status = S_READ_FAILED; r.note = RunLog.describe(ex); }
                    log.error("[" + u.getKey() + "] universe güvenlik bilgisi okunamadı", ex);
                }
                if (++read % 50 == 0 || read == byUniverse.size()) log.info("Okunan universe: " + read + "/" + byUniverse.size());
            }
            writeBackup(backupCsv, current, tree, groups, levels, store);
            log.info("Mevcut yetkilerin yedeği: " + backupCsv);

            logCounts(rows, log);
            writePlan(planCsv, rows);
            log.info("Plan raporu: " + planCsv);

            if (!apply) {
                log.info("DRY-RUN bitti. CSV'yi kontrol edin; uygunsa aynı komutu --apply ile çalıştırın.");
                return 0;
            }

            // ---- 5) Uygula: universe universe (biri hata verirse diğerleri devam eder)
            List<Integer> saved = new ArrayList<>();
            int toSave = 0;
            for (List<Row> lr : byUniverse.values()) if (has(lr, S_ADD)) toSave++;
            int done = 0;
            for (Map.Entry<Integer, List<Row>> u : byUniverse.entrySet()) {
                if (!has(u.getValue(), S_ADD)) continue;
                done++;
                try {
                    IInfoObjects objs = store.query("SELECT * FROM CI_APPOBJECTS WHERE SI_ID=" + u.getKey());
                    if (objs.size() != 1) throw new IllegalStateException("SI_ID ile " + objs.size() + " nesne döndü");
                    IInfoObject o = (IInfoObject) objs.get(0);
                    for (Row r : u.getValue()) {
                        if (S_ADD.equals(r.status)) SecurityOps.addAccessLevel(o, r.groupId, r.levelId);
                    }
                    store.commit(objs);
                    saved.add(u.getKey());
                } catch (Exception ex) {
                    for (Row r : u.getValue()) {
                        if (S_ADD.equals(r.status)) { r.status = S_FAILED; r.note = RunLog.describe(ex); }
                    }
                    log.error("[" + u.getKey() + "] " + u.getValue().get(0).universePath + " kaydedilemedi", ex);
                }
                if (done % 25 == 0 || done == toSave) log.info("Kaydedilen universe: " + done + "/" + toSave);
            }

            // ---- 6) Doğrula: CMS'ten tekrar oku
            for (Integer id : saved) {
                Map<Integer, List<Integer>> explicit = null;
                String err = null;
                try {
                    IInfoObject o = queryOne(store, id);
                    if (o != null) explicit = SecurityOps.explicitAccessLevels(o);
                    else err = "tekrar okunamadı";
                } catch (Exception ex) {
                    err = RunLog.describe(ex);
                }
                for (Row r : byUniverse.get(id)) {
                    if (!S_ADD.equals(r.status)) continue;
                    if (explicit != null && SecurityOps.hasAccessLevel(explicit, r.groupId, r.levelId)) {
                        r.status = S_ADDED;
                    } else {
                        r.status = S_VERIFY_FAILED;
                        r.note = err != null ? err : "tekrar okununca atama görülmedi";
                        log.warn("[" + r.universePath + "] " + r.entry.group + " / " + r.entry.accessLevel + " doğrulanamadı: " + r.note);
                    }
                }
            }
            logCounts(rows, log);
            writePlan(planCsv, rows);
            log.info("Sonuç raporu: " + planCsv);

            int bad = count(rows, S_FAILED) + count(rows, S_VERIFY_FAILED);
            int toAdd = count(rows, S_ADDED) + bad;
            if (toAdd > 0 && count(rows, S_ADDED) == 0) return 2;
            int skipped = rows.size() - count(rows, S_ADDED) - count(rows, S_ALREADY) - count(rows, S_DUPLICATE);
            return bad > 0 || skipped > 0 ? 1 : 0;
        }
    }

    // ------------------------------------------------------------------ CMS okuma

    private static IInfoObject queryOne(IInfoStore store, int id) throws SDKException {
        IInfoObjects objs = store.query("SELECT * FROM CI_APPOBJECTS WHERE SI_ID=" + id);
        return objs.size() == 1 ? (IInfoObject) objs.get(0) : null;
    }

    static UniverseTree loadTree(IInfoStore store) throws SDKException {
        UniverseTree tree = new UniverseTree();
        // Klasörler ve universe'ler ayrı sorgularla (biri sorun çıkarırsa log'daki sayılardan anlaşılsın)
        for (Object x : store.query("SELECT TOP 200000 SI_ID, SI_NAME, SI_PARENTID, SI_KIND FROM CI_APPOBJECTS WHERE SI_KIND='Folder'")) {
            IInfoObject o = (IInfoObject) x;
            tree.addFolder(o.getID(), o.getParentID(), o.getTitle());
        }
        // UNX: SI_KIND='DSL.Universe', UNV: SI_KIND='Universe' (ayrı sorgular: log'daki sayılar türe göre)
        for (Object x : store.query("SELECT TOP 200000 SI_ID, SI_NAME, SI_PARENTID, SI_KIND, SI_CUID FROM CI_APPOBJECTS WHERE SI_KIND='DSL.Universe'")) {
            IInfoObject o = (IInfoObject) x;
            tree.addUniverse(o.getID(), o.getParentID(), o.getTitle(), o.getCUID(), false);
        }
        for (Object x : store.query("SELECT TOP 200000 SI_ID, SI_NAME, SI_PARENTID, SI_KIND, SI_CUID FROM CI_APPOBJECTS WHERE SI_KIND='Universe'")) {
            IInfoObject o = (IInfoObject) x;
            tree.addUniverse(o.getID(), o.getParentID(), o.getTitle(), o.getCUID(), true);
        }
        return tree;
    }

    /** CUID / SI_ID ile CMS'in üç tablosunda doğrudan arama (teşhis + ağaçta görünmeyen universe'ler için). */
    static final class Direct {
        String table, kind, name, cuid;
        int id, parentId;
    }

    private static Direct lookupDirect(IInfoStore store, UniverseRef ref) {
        // Değer UniverseRef'te doğrulandı: CUID harf/rakam/_.- , SI_ID sadece rakam -> sorguya güvenle konur
        String where = ref.isCuid() ? "SI_CUID='" + ref.getValue() + "'" : "SI_ID=" + Long.parseLong(ref.getValue());
        for (String table : new String[] {"CI_APPOBJECTS", "CI_INFOOBJECTS", "CI_SYSTEMOBJECTS"}) {
            try {
                IInfoObjects objs = store.query("SELECT TOP 5 SI_ID, SI_NAME, SI_KIND, SI_PARENTID, SI_CUID FROM " + table + " WHERE " + where);
                if (objs.size() > 0) {
                    IInfoObject o = (IInfoObject) objs.get(0);
                    Direct d = new Direct();
                    d.table = table;
                    d.kind = o.getKind();
                    d.name = o.getTitle();
                    d.cuid = o.getCUID();
                    d.id = o.getID();
                    d.parentId = o.getParentID();
                    return d;
                }
            } catch (Exception ignored) {
                // bir tabloda sorgu hatası diğerlerini engellemesin
            }
        }
        return null;
    }

    static NameIndex loadNames(IInfoStore store, String query) throws SDKException {
        NameIndex idx = new NameIndex();
        for (Object x : store.query(query)) {
            IInfoObject o = (IInfoObject) x;
            idx.add(o.getID(), o.getTitle(), o.getCUID());
        }
        return idx;
    }

    /** Yedekte geçen ama grup/access level olmayan principal'ların (kullanıcılar vb.) adları. */
    static Map<Integer, String> principalNames(IInfoStore store, List<Integer> ids) throws SDKException {
        Map<Integer, String> r = new HashMap<>();
        for (int from = 0; from < ids.size(); from += BATCH_SIZE) {
            StringBuilder in = new StringBuilder();
            for (Integer id : ids.subList(from, Math.min(from + BATCH_SIZE, ids.size()))) {
                if (in.length() > 0) in.append(',');
                in.append(id);
            }
            for (Object x : store.query("SELECT TOP " + (BATCH_SIZE * 2) + " SI_ID, SI_NAME, SI_KIND FROM CI_SYSTEMOBJECTS WHERE SI_ID IN (" + in + ")")) {
                IInfoObject o = (IInfoObject) x;
                r.put(o.getID(), o.getTitle() + " (" + o.getKind() + ")");
            }
        }
        return r;
    }

    // ------------------------------------------------------------------ Ad indeksi

    /**
     * Grup / access level arama. Listedeki değer şunlardan biri olabilir:
     *   - SI_ID   (sadece rakam, örn. 4512)  -> doğrudan ID
     *   - CUID    (örn. AZx3Kq...)            -> SI_CUID
     *   - ad      (CMC'deki ad)               -> önce birebir, yoksa Türkçe kurallarla büyük/küçük harf duyarsız
     * Sadece rakamdan oluşan değer o SI_ID'de nesne yoksa ad olarak da aranır.
     */
    static final class NameIndex {
        private final Map<String, List<Integer>> exact = new HashMap<>();
        private final Map<String, List<Integer>> upper = new HashMap<>();
        private final Map<String, Integer> cuids = new HashMap<>();
        private final Map<Integer, String> idToCuid = new HashMap<>();
        private final Map<Integer, String> names = new HashMap<>();

        void add(int id, String name) { add(id, name, null); }

        void add(int id, String name, String cuid) {
            String n = name == null ? "" : name.trim();
            names.put(id, n);
            put(exact, n, id);
            put(upper, n.toUpperCase(TR), id);
            if (cuid != null && !cuid.trim().isEmpty()) {
                cuids.put(cuid.trim(), id);
                idToCuid.put(id, cuid.trim());
            }
        }

        private static void put(Map<String, List<Integer>> m, String k, int id) {
            List<Integer> l = m.get(k);
            if (l == null) m.put(k, l = new ArrayList<>());
            if (!l.contains(id)) l.add(id);
        }

        List<Integer> find(String value) {
            String n = value.trim();
            List<Integer> r = new ArrayList<>();
            if (n.matches("\\d{1,10}")) {
                try {
                    int id = Integer.parseInt(n);
                    if (names.containsKey(id)) { r.add(id); return r; }
                } catch (NumberFormatException ignored) { }
            }
            Integer byCuid = cuids.get(n);
            if (byCuid != null) { r.add(byCuid); return r; }
            List<Integer> l = exact.get(n);
            if (l == null) l = upper.get(n.toUpperCase(TR));
            if (l != null) r.addAll(l);
            return r;
        }

        String name(int id) { return names.get(id); }

        String cuid(int id) { return idToCuid.get(id); }

        String names(List<Integer> ids) {
            List<String> s = new ArrayList<>();
            for (Integer id : ids) s.add(names.containsKey(id) ? names.get(id) : String.valueOf(id));
            return String.join(", ", s);
        }

        int size() { return names.size(); }
    }

    // ------------------------------------------------------------------ Raporlar

    private static void writeBackup(Path file, Map<Integer, Map<Integer, List<Integer>>> current, UniverseTree tree,
                                    NameIndex groups, NameIndex levels, IInfoStore store) throws IOException, SDKException {
        List<Integer> unknown = new ArrayList<>();
        for (Map<Integer, List<Integer>> m : current.values()) {
            for (Integer p : m.keySet()) if (groups.name(p) == null && !unknown.contains(p)) unknown.add(p);
        }
        Map<Integer, String> others = principalNames(store, unknown);

        Files.createDirectories(file.getParent());
        try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            w.write('﻿');
            w.write("UNIVERSE_SI_ID;UNIVERSE_YOL;PRINCIPAL_ID;PRINCIPAL_AD;ACCESS_LEVEL_ID;ACCESS_LEVEL_AD\r\n");
            for (Map.Entry<Integer, Map<Integer, List<Integer>>> u : current.entrySet()) {
                String path = tree.pathOf(u.getKey());
                if (u.getValue().isEmpty()) {
                    w.write(u.getKey() + ";" + cell(path) + ";;(açık yetki yok);;\r\n");
                    continue;
                }
                for (Map.Entry<Integer, List<Integer>> p : u.getValue().entrySet()) {
                    String pname = groups.name(p.getKey()) != null ? groups.name(p.getKey()) + " (UserGroup)" : others.get(p.getKey());
                    if (p.getValue().isEmpty()) {
                        w.write(u.getKey() + ";" + cell(path) + ";" + p.getKey() + ";" + cell(pname) + ";;(sadece advanced rights)\r\n");
                    }
                    for (Integer role : p.getValue()) {
                        w.write(u.getKey() + ";" + cell(path) + ";" + p.getKey() + ";" + cell(pname) + ";"
                                + role + ";" + cell(levels.name(role)) + "\r\n");
                    }
                }
            }
        }
    }

    /** Excel'de doğrudan açılsın diye UTF-8 BOM + ';' ayraç. */
    static void writePlan(Path file, List<Row> rows) throws IOException {
        Files.createDirectories(file.getParent());
        try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            w.write('﻿');
            w.write("DURUM;SATIR;UNIVERSE_LISTE;UNIVERSE_YOL;UNIVERSE_CUID;UNIVERSE_SI_ID;GRUP_LISTE;GRUP_ID;GRUP_CMS_AD;ACCESS_LEVEL_LISTE;ACCESS_LEVEL_ID;ACCESS_LEVEL_CMS_AD;NOT\r\n");
            for (Row r : rows) {
                AssignmentList.Entry e = r.entry;
                w.write(cell(r.status) + ";" + (e == null ? "" : String.valueOf(e.line)) + ";"
                        + cell(e == null ? null : e.universe) + ";" + cell(r.universePath) + ";" + cell(r.universeCuid) + ";"
                        + num(r.universeId) + ";" + cell(e == null ? null : e.group) + ";" + num(r.groupId) + ";" + cell(r.groupName) + ";"
                        + cell(e == null ? null : e.accessLevel) + ";" + num(r.levelId) + ";" + cell(r.levelName) + ";"
                        + cell(r.note) + "\r\n");
            }
        }
    }

    static String cell(String s) {
        if (s == null) return "";
        if (s.indexOf(';') < 0 && s.indexOf('"') < 0 && s.indexOf('\n') < 0 && s.indexOf('\r') < 0) return s;
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private static String num(int v) { return v > 0 ? String.valueOf(v) : ""; }

    private static String ids(List<UniverseTree.Node> nodes) {
        List<String> s = new ArrayList<>();
        for (UniverseTree.Node n : nodes) s.add(n.type() + " " + n.id + "/" + n.cuid);
        return String.join(", ", s);
    }

    private static boolean has(List<Row> rows, String status) {
        for (Row r : rows) if (status.equals(r.status)) return true;
        return false;
    }

    private static int count(List<Row> rows, String status) {
        int n = 0;
        for (Row r : rows) if (status.equals(r.status)) n++;
        return n;
    }

    private static void logCounts(List<Row> rows, RunLog log) {
        Map<String, Integer> c = new TreeMap<>();
        for (Row r : rows) {
            Integer n = c.get(r.status);
            c.put(r.status, n == null ? 1 : n + 1);
        }
        log.info("Durumlar: " + c);
    }

    static final class Row {
        final AssignmentList.Entry entry;
        String status, note, universePath, universeCuid, groupName, levelName;
        int universeId, groupId, levelId;

        Row(AssignmentList.Entry entry) { this.entry = entry; }
    }
}
