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
 *   UniverseSecurityExportApp <credentials.json> [--env HOST:6400] [--folder /Universes/AKBANK] [--no-folders]
 *
 *   --env        : credentials.json'da birden fazla ortam varsa hangisi
 *   --folder     : sadece bu klasör ve altındakiler (verilmezse tüm Universes ağacı)
 *   --no-folders : klasör satırlarını yazma, sadece universe'ler
 *
 * Her satır: bir nesnedeki bir açık (explicit) principal + access level.
 * Klasörler de yazılır, çünkü universe'lerdeki miras (inherited) yetkiler üst klasörlerden gelir:
 * bir universe'ün tam yetkisi = kendi satırları + yolundaki klasörlerin satırları.
 * Advanced rights tek tek yazılmaz; access level'ı olmayan principal "sadece advanced rights" notuyla görünür.
 *
 * Çıkış kodu: 0 = başarılı, 1 = bazı nesneler okunamadı, 2 = hata.
 */
public final class UniverseSecurityExportApp {

    private static final int BATCH_SIZE = 100;
    private static final String ROOT_PATH = UniverseRef.ROOT;

    private static final String USAGE =
            "Kullanım: UniverseSecurityExportApp <credentials.json> [--env HOST:6400] [--folder /Universes/AKBANK] [--no-folders]";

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
        for (int i = 0; i < args.length; i++) {
            if ("--env".equalsIgnoreCase(args[i]) && i + 1 < args.length) envArg = args[++i];
            else if ("--folder".equalsIgnoreCase(args[i]) && i + 1 < args.length) folderArg = args[++i];
            else if ("--no-folders".equalsIgnoreCase(args[i])) folders = false;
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
                + (folders ? ", klasörler dahil" : ", sadece universe'ler"));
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
            log.info("Okunacak nesne: " + targets.size());

            // ---- 3) Güvenlik bilgisini oku (BATCH_SIZE'lık gruplar)
            Map<Integer, Map<Integer, List<Integer>>> security = new HashMap<>();
            Map<Integer, String> errors = new HashMap<>();
            for (int from = 0; from < targets.size(); from += BATCH_SIZE) {
                List<Target> part = targets.subList(from, Math.min(from + BATCH_SIZE, targets.size()));
                StringBuilder in = new StringBuilder();
                for (Target t : part) {
                    if (in.length() > 0) in.append(',');
                    in.append(t.id);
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
                for (Target t : part) {
                    IInfoObject o = objs.get(t.id);
                    if (o == null) { errors.put(t.id, "CMS'ten okunamadı"); continue; }
                    try {
                        security.put(t.id, SecurityOps.explicitAccessLevels(o));
                    } catch (Exception ex) {
                        errors.put(t.id, RunLog.describe(ex));
                        log.error("[" + t.path + "] güvenlik bilgisi okunamadı", ex);
                    }
                }
                log.info("Okunan: " + Math.min(from + BATCH_SIZE, targets.size()) + "/" + targets.size());
            }

            // ---- 4) Grup olmayan principal'ların (kullanıcılar vb.) adları
            Set<Integer> unknown = new LinkedHashSet<>();
            for (Map<Integer, List<Integer>> m : security.values()) {
                for (Integer p : m.keySet()) if (groups.name(p) == null) unknown.add(p);
            }
            Map<Integer, String[]> others = principalInfo(store, new ArrayList<>(unknown));

            // ---- 5) CSV
            int lines = write(csv, targets, security, errors, groups, levels, others);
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

    /** Excel'de doğrudan açılsın diye UTF-8 BOM + ';' ayraç. */
    private static int write(Path file, List<Target> targets, Map<Integer, Map<Integer, List<Integer>>> security,
                             Map<Integer, String> errors, UniverseSecurityApp.NameIndex groups,
                             UniverseSecurityApp.NameIndex levels, Map<Integer, String[]> others) throws IOException {
        Files.createDirectories(file.getParent());
        int n = 0;
        try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            w.write('﻿');
            w.write("TUR;YOL;AD;SI_ID;CUID;PRINCIPAL_TUR;PRINCIPAL_ID;PRINCIPAL_AD;PRINCIPAL_CUID;"
                    + "ACCESS_LEVEL_ID;ACCESS_LEVEL_AD;ACCESS_LEVEL_CUID;NOT\r\n");
            for (Target t : targets) {
                String head = t.type + ";" + cell(t.path) + ";" + cell(t.name) + ";" + t.id + ";" + cell(t.cuid) + ";";
                if (errors.containsKey(t.id)) {
                    w.write(head + EMPTY_PRINCIPAL + cell("OKUNAMADI: " + errors.get(t.id)) + "\r\n");
                    n++;
                    continue;
                }
                Map<Integer, List<Integer>> m = security.get(t.id);
                if (m == null || m.isEmpty()) {
                    w.write(head + EMPTY_PRINCIPAL + "açık yetki yok (sadece miras)\r\n");
                    n++;
                    continue;
                }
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
                    String phead = head + cell(ptype) + ";" + p.getKey() + ";" + cell(pname) + ";" + cell(pcuid) + ";";
                    if (p.getValue().isEmpty()) {
                        w.write(phead + ";;;sadece advanced rights\r\n");
                        n++;
                    }
                    for (Integer role : p.getValue()) {
                        w.write(phead + role + ";" + cell(levels.name(role)) + ";" + cell(levels.cuid(role)) + ";\r\n");
                        n++;
                    }
                }
            }
        }
        return n;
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
