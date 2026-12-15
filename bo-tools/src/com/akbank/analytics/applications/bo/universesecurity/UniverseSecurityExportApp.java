package com.akbank.analytics.applications.bo.universesecurity;

import com.akbank.analytics.applications.bo.app.RunLog;
import com.akbank.analytics.applications.bo.common.BoLogon;
import com.akbank.analytics.applications.bo.config.AppConfig;
import com.akbank.analytics.applications.bo.credential.SboxCredentialProvider;
import com.akbank.analytics.applications.bo.model.BoEnvironment;
import com.akbank.analytics.applications.bo.model.Credential;
import com.akbank.analytics.applications.bo.sdk.BoSession;
import com.crystaldecisions.sdk.occa.infostore.IInfoObject;
import com.crystaldecisions.sdk.occa.infostore.IInfoStore;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Ortamdaki universe'lerin (UNX + UNV) ve universe klasörlerinin CMC > User Security bilgisini Excel'de açılan
 * CSV'ye döker. SADECE OKUR: CMS'te hiçbir şey değişmez.
 *
 * Kullanım:
 *   UniverseSecurityExportApp <credentials.json> [--env HOST:6400] [--folder /Universes/AKBANK] [--no-folders] [--explicit-only]
 *
 *   --env        : credentials.json'da birden fazla ortam varsa hangisi
 *   --folder     : sadece bu klasör ve altındakiler (verilmezse tüm Universes ağacı)
 *   --no-folders    : klasör satırlarını yazma, sadece universe'ler
 *   --explicit-only : miras (inherited) satırlarını yazma, sadece nesnenin kendi açık yetkileri
 *
 * Her satır: bir nesnedeki bir açık (explicit) principal + access level.
 * Miras (inherited): CMC'nin User Security ekranı gibi, her nesnenin altına yolundaki üst klasörlerin
 * (en üstte /Universes) açık yetkileri de "MIRAS" olarak, kaynak klasörüyle yazılır. Bu hesaplamadır:
 * üst klasördeki yetkinin alt nesnelere geçtiği varsayılır (BO varsayılanı). Bir nesnede ya da principal'da
 * mirasın kapatıldığı / "sadece bu nesne" olarak verilmiş advanced rights durumları ayırt edilmez.
 * Advanced rights tek tek yazılmaz; access level'ı olmayan principal "sadece advanced rights" notuyla görünür.
 *
 * Çıkış kodu: 0 = başarılı, 1 = bazı nesneler okunamadı, 2 = hata.
 */
public final class UniverseSecurityExportApp {

    private static final int BATCH_SIZE = 100;
    private static final String ROOT_PATH = UniverseRef.ROOT;

    private static final String USAGE =
            "Kullanım: UniverseSecurityExportApp <credentials.json> [--env HOST:6400] [--folder /Universes/AKBANK] [--no-folders] [--explicit-only]";

    public static void main(String[] args) {
        int exitCode;
        RunLog log = null;
        try {
            Path base = Paths.get(System.getProperty("user.dir"));
            log = RunLog.open(base.resolve("logs"), "universe_security_export");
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

    /** Dökülecek nesne. */
    static final class Target {
        int id;
        String type, path, name, cuid;
    }

    private static int run(String[] args, Path base, RunLog log) throws Exception {
        // ---- Parametreler
        List<String> positional = new ArrayList<>();
        String envArg = null;
        String folderArg = null;
        boolean folders = true;
        boolean inherited = true;
        for (int i = 0; i < args.length; i++) {
            if ("--env".equalsIgnoreCase(args[i]) && i + 1 < args.length) envArg = args[++i];
            else if ("--folder".equalsIgnoreCase(args[i]) && i + 1 < args.length) folderArg = args[++i];
            else if ("--no-folders".equalsIgnoreCase(args[i])) folders = false;
            else if ("--explicit-only".equalsIgnoreCase(args[i])) inherited = false;
            else positional.add(args[i]);
        }
        if (positional.size() != 1) {
            log.error(USAGE);
            log.error("1 parametre (credentials.json) bekleniyordu, " + positional.size() + " geldi. "
                    + "Bu uygulama liste dosyası almaz; boşluk içeren değerleri \"tırnak\" içine alın. Gelenler:");
            for (int i = 0; i < positional.size(); i++) log.error("  [" + (i + 1) + "] " + positional.get(i));
            return 2;
        }
        String folderPrefix = folderArg == null ? null : folderPath(folderArg);
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());

        log.info("Başladı (sadece okuma, CMS'te hiçbir şey değişmez).");
        log.info("Kapsam: " + (folderPrefix == null ? "tüm Universes ağacı" : folderPrefix + " ve altı")
                + (folders ? ", klasörler dahil" : ", sadece universe'ler")
                + (inherited ? ", miras (inherited) yetkiler dahil" : ", sadece açık yetkiler"));
        log.info("Log: " + log.getPath());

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
        Path csv = base.resolve("reports").resolve("universe_security_export_" + stamp + ".csv");

        try (BoSession session = BoLogon.logonWithRetry(cms, boCredential, log)) {
            IInfoStore store = session.getInfoStore();
            log.info("[" + cms + "] Bağlanıldı.");

            // ---- 1) Ad indeksleri ve ağaç
            UniverseSecurityApp.NameIndex groups = UniverseSecurityApp.loadNames(store,
                    "SELECT TOP 200000 SI_ID, SI_NAME, SI_CUID FROM CI_SYSTEMOBJECTS WHERE SI_KIND='UserGroup'");
            UniverseSecurityApp.NameIndex levels = UniverseSecurityApp.loadNames(store,
                    "SELECT TOP 20000 SI_ID, SI_NAME, SI_CUID FROM CI_SYSTEMOBJECTS WHERE SI_KIND='CustomRole'");
            UniverseTree tree = UniverseSecurityApp.loadTree(store);
            log.info("CMS: " + groups.size() + " grup, " + levels.size() + " access level, "
                    + tree.folderCount() + " klasör, " + tree.rawCount(false) + " UNX + " + tree.rawCount(true) + " UNV universe ("
                    + tree.universeCount() + " tanesi Universes köküne bağlı).");

            // ---- 2) Hedefler: kök + köke bağlı klasörler / universe'ler (kapsam filtresiyle)
            List<Target> targets = selectTargets(tree, folderPrefix, folders);
            if (targets.isEmpty()) {
                log.error("Kapsamda nesne yok. --folder yolunu kontrol edin ya da kullanıcının universe görme yetkisi olmayabilir.");
                return 2;
            }
            // Okunacaklar: hedefler + (miras için) yollarındaki üst klasörler, kapsam dışında olsalar da
            Map<Integer, String> readPaths = new java.util.LinkedHashMap<>();
            for (Target t : targets) {
                readPaths.put(t.id, t.path);
                if (inherited) for (Integer a : ancestors(tree, t.id)) readPaths.put(a, pathOf(tree, a));
            }
            log.info("Dökülecek nesne: " + targets.size() + ", okunacak nesne (üst klasörler dahil): " + readPaths.size());

            // ---- 3) Güvenlik bilgisini oku (BATCH_SIZE'lık gruplar)
            Map<Integer, Map<Integer, List<Integer>>> security = new HashMap<>();
            Map<Integer, String> errors = new HashMap<>();
            List<Integer> readIds = new ArrayList<>(readPaths.keySet());
            for (int from = 0; from < readIds.size(); from += BATCH_SIZE) {
                List<Integer> part = readIds.subList(from, Math.min(from + BATCH_SIZE, readIds.size()));
                StringBuilder in = new StringBuilder();
                for (Integer id : part) {
                    if (in.length() > 0) in.append(',');
                    in.append(id);
                }
                Map<Integer, IInfoObject> objs = new HashMap<>();
                try {
                    for (Object x : store.query("SELECT TOP " + (BATCH_SIZE * 2) + " * FROM CI_APPOBJECTS WHERE SI_ID IN (" + in + ")")) {
                        IInfoObject o = (IInfoObject) x;
                        objs.put(o.getID(), o);
                    }
                } catch (Exception ex) {
                    log.error("Toplu okuma hatası (" + part.size() + " nesne), bu grup atlandı", ex);
                }
                for (Integer id : part) {
                    IInfoObject o = objs.get(id);
                    if (o == null) { errors.put(id, "CMS'ten okunamadı"); continue; }
                    try {
                        security.put(id, SecurityOps.explicitAccessLevels(o));
                    } catch (Exception ex) {
                        errors.put(id, RunLog.describe(ex));
                        log.error("[" + readPaths.get(id) + "] güvenlik bilgisi okunamadı", ex);
                    }
                }
                log.info("Okunan: " + Math.min(from + BATCH_SIZE, readIds.size()) + "/" + readIds.size());
            }
            if (inherited && errors.containsKey(UniverseTree.ROOT_ID)) {
                log.warn("Kök klasör (/Universes) okunamadı: kökten gelen miras yetkiler raporda yok.");
            }

            // ---- 4) Grup olmayan principal'ların (kullanıcılar vb.) adları
            Set<Integer> unknown = new LinkedHashSet<>();
            for (Map<Integer, List<Integer>> m : security.values()) {
                for (Integer p : m.keySet()) if (groups.name(p) == null) unknown.add(p);
            }
            Map<Integer, String[]> others = principalInfo(store, new ArrayList<>(unknown));

            // ---- 5) CSV
            int lines = write(csv, buildLines(targets, tree, inherited, security, errors, groups, levels, others));
            log.info("Yazılan satır: " + lines + ", okunamayan nesne: " + errors.size());
            log.info("Rapor: " + csv);
            // Kök klasör (95) bazı ortamlarda CI_APPOBJECTS'te dönmeyebilir: tek başına hata sayılmaz
            int realErrors = errors.size() - (errors.containsKey(UniverseTree.ROOT_ID) ? 1 : 0);
            if (security.isEmpty()) return 2;
            return realErrors == 0 ? 0 : 1;
        }
    }

    /** "/Universes/AKBANK" biçimine getirir (uzantı eklemez). */
    static String folderPath(String text) {
        return UniverseRef.normalizePath(text);
    }

    static boolean inScope(String path, String prefix) {
        if (prefix == null) return true;
        String p = path.toUpperCase(Locale.ROOT);
        String f = prefix.toUpperCase(Locale.ROOT);
        return p.equals(f) || p.startsWith(f + "/");
    }

    static List<Target> selectTargets(UniverseTree tree, String folderPrefix, boolean folders) {
        List<Target> r = new ArrayList<>();
        if (folders && inScope(ROOT_PATH, folderPrefix)) {
            Target root = new Target();
            root.id = UniverseTree.ROOT_ID;
            root.type = "Folder";
            root.path = ROOT_PATH;
            root.name = "Universes";
            r.add(root);
        }
        for (UniverseTree.Node n : tree.all()) {
            if (!n.universe && !folders) continue;
            String path = tree.pathOf(n.id);
            if (path == null || !inScope(path, folderPrefix)) continue;
            Target t = new Target();
            t.id = n.id;
            t.type = n.type();
            t.path = path;
            t.name = n.name;
            t.cuid = n.cuid;
            r.add(t);
        }
        // Yola göre sıralı: klasör, hemen altında içindekiler
        Collections.sort(r, new Comparator<Target>() {
            @Override
            public int compare(Target a, Target b) {
                return a.path.compareToIgnoreCase(b.path);
            }
        });
        return r;
    }

    static final String HEADER = "TUR;YOL;AD;SI_ID;CUID;YETKI;KAYNAK_YOL;PRINCIPAL_TUR;PRINCIPAL_ID;PRINCIPAL_AD;PRINCIPAL_CUID;"
            + "ACCESS_LEVEL_ID;ACCESS_LEVEL_AD;ACCESS_LEVEL_CUID;NOT";

    /** Üst klasörler: en yakın üstten köke (95 dahil) doğru. Ağaçta zincir kopuksa orada durur. */
    static List<Integer> ancestors(UniverseTree tree, int id) {
        List<Integer> r = new ArrayList<>();
        if (id == UniverseTree.ROOT_ID) return r;
        UniverseTree.Node n = tree.get(id);
        int depth = 0;
        while (n != null && depth++ < 64) {
            int parent = n.parentId;
            r.add(parent);
            if (parent == UniverseTree.ROOT_ID) break;
            n = tree.get(parent);
        }
        return r;
    }

    static String pathOf(UniverseTree tree, int id) {
        if (id == UniverseTree.ROOT_ID) return ROOT_PATH;
        String p = tree.pathOf(id);
        return p != null ? p : "SI_ID " + id;
    }

    /**
     * CSV satırları (başlık hariç). Her hedef için: kendi açık yetkileri (YETKI=ACIK), ardından
     * miras açıksa yolundaki üst klasörlerinkiler en yakından köke doğru (YETKI=MIRAS, KAYNAK_YOL=klasör).
     */
    static List<String> buildLines(List<Target> targets, UniverseTree tree, boolean inherited,
                                   Map<Integer, Map<Integer, List<Integer>>> security, Map<Integer, String> errors,
                                   UniverseSecurityApp.NameIndex groups, UniverseSecurityApp.NameIndex levels,
                                   Map<Integer, String[]> others) {
        List<String> out = new ArrayList<>();
        for (Target t : targets) {
            String head = t.type + ";" + cell(t.path) + ";" + cell(t.name) + ";" + t.id + ";" + cell(t.cuid) + ";";
            int before = out.size();

            if (errors.containsKey(t.id)) {
                out.add(head + "ACIK;" + cell(t.path) + ";" + EMPTY_PRINCIPAL + cell("OKUNAMADI: " + errors.get(t.id)));
            } else {
                principalLines(out, head + "ACIK;" + cell(t.path) + ";", security.get(t.id), groups, levels, others);
            }
            if (inherited) {
                for (Integer a : ancestors(tree, t.id)) {
                    String src = pathOf(tree, a);
                    if (errors.containsKey(a)) {
                        if (a != UniverseTree.ROOT_ID) {   // kök okunamazsa log'da bir kez uyarılıyor
                            out.add(head + "MIRAS;" + cell(src) + ";" + EMPTY_PRINCIPAL + cell("OKUNAMADI: " + errors.get(a)));
                        }
                        continue;
                    }
                    principalLines(out, head + "MIRAS;" + cell(src) + ";", security.get(a), groups, levels, others);
                }
            }
            if (out.size() == before) {
                out.add(head + (inherited ? "-;;" : "ACIK;" + cell(t.path) + ";") + EMPTY_PRINCIPAL
                        + (inherited ? "yetki yok (ne açık ne miras)" : "açık yetki yok"));
            }
        }
        return out;
    }

    private static void principalLines(List<String> out, String prefix, Map<Integer, List<Integer>> m,
                                       UniverseSecurityApp.NameIndex groups, UniverseSecurityApp.NameIndex levels,
                                       Map<Integer, String[]> others) {
        if (m == null) return;
        for (Map.Entry<Integer, List<Integer>> p : m.entrySet()) {
            String gname = groups.name(p.getKey());
            String ptype, pname, pcuid;
            if (gname != null) {
                ptype = "UserGroup";
                pname = gname;
                pcuid = groups.cuid(p.getKey());
            } else {
                String[] o = others.get(p.getKey());   // {ad, tür, cuid}
                ptype = o == null ? "?" : o[1];
                pname = o == null ? "(bulunamadı)" : o[0];
                pcuid = o == null ? null : o[2];
            }
            String phead = prefix + cell(ptype) + ";" + p.getKey() + ";" + cell(pname) + ";" + cell(pcuid) + ";";
            if (p.getValue().isEmpty()) out.add(phead + ";;;sadece advanced rights");
            for (Integer role : p.getValue()) {
                out.add(phead + role + ";" + cell(levels.name(role)) + ";" + cell(levels.cuid(role)) + ";");
            }
        }
    }

    /** Excel'de doğrudan açılsın diye UTF-8 BOM + ';' ayraç. */
    private static int write(Path file, List<String> lines) throws IOException {
        Files.createDirectories(file.getParent());
        try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write(HEADER + "\r\n");
            for (String l : lines) w.write(l + "\r\n");
        }
        return lines.size();
    }

    /** PRINCIPAL_TUR ... ACCESS_LEVEL_CUID boş (7 kolon), ardından NOT. */
    private static final String EMPTY_PRINCIPAL = ";;;;;;;";

    /** Grup olmayan principal'lar (kullanıcılar vb.): SI_ID -> {ad, tür, cuid}. */
    private static Map<Integer, String[]> principalInfo(IInfoStore store, List<Integer> ids) throws com.crystaldecisions.sdk.exception.SDKException {
        Map<Integer, String[]> r = new HashMap<>();
        for (int from = 0; from < ids.size(); from += BATCH_SIZE) {
            StringBuilder in = new StringBuilder();
            for (Integer id : ids.subList(from, Math.min(from + BATCH_SIZE, ids.size()))) {
                if (in.length() > 0) in.append(',');
                in.append(id);
            }
            for (Object x : store.query("SELECT TOP " + (BATCH_SIZE * 2) + " SI_ID, SI_NAME, SI_KIND, SI_CUID FROM CI_SYSTEMOBJECTS WHERE SI_ID IN (" + in + ")")) {
                IInfoObject o = (IInfoObject) x;
                r.put(o.getID(), new String[] {o.getTitle(), o.getKind(), o.getCUID()});
            }
        }
        return r;
    }

    private static String cell(String s) {
        return UniverseSecurityApp.cell(s);
    }
}
