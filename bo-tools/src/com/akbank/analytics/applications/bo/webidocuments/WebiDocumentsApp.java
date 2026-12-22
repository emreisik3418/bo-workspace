package com.akbank.analytics.applications.bo.webidocuments;

import com.akbank.analytics.applications.bo.app.RunLog;
import com.akbank.analytics.applications.bo.common.BoLogon;
import com.akbank.analytics.applications.bo.config.AppConfig;
import com.akbank.analytics.applications.bo.credential.SboxCredentialProvider;
import com.akbank.analytics.applications.bo.model.BoEnvironment;
import com.akbank.analytics.applications.bo.model.Credential;
import com.akbank.analytics.applications.bo.sdk.BoSession;
import com.crystaldecisions.sdk.framework.IEnterpriseSession;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Webi raporlarının (Public Folders + kişisel klasörler + Inbox) sorgu (data provider) ve universe bilgilerini
 * EXT.EXT_TBOE_SDK_METADATA_WEBIREP tablosuna yazar. Satır = raporun bir sorgusu. Günlük çalışacak şekilde ARTIMLI:
 *   - DB'de olmayan rapor        -> eklenir
 *   - UPDATED_TIME değişmiş rapor -> satırları yenilenir
 *   - sorgusu boş satırı olan    -> tekrar denenir (önceki REST hatası vb.)
 *   - değişmemiş rapor           -> dokunulmaz, REST'e gidilmez
 *   - CMS listesinde olmayan     -> DB'den silinir (sadece liste tam okunduysa)
 * Her rapor işlenir işlenmez DB'ye yazılır (rapor başına COMMIT) ve sunucuda kapatılır; iş yarıda kesilirse
 * o ana kadar yazılanlar kalır, ertesi çalıştırma kaldığı yerden devam eder (yazılanlar "değişmemiş" sayılır).
 *
 * Kullanım:
 *   WebiDocumentsApp <credentials.json> [--env HOST:6400 | --env all] [--rest http://HOST:6405/biprws]
 *                    [--scope all|public] [--include-temp] [--max-minutes N] [--folder "/Public Folders/AKBANK"] [--limit N]
 *                    [--no-query] [--full] [--table SEMA.TABLO] [--apply] [--force]
 *
 *   --env      : ortam (credentials.json system.cms); "all" = tüm ortamlar sırayla, biri hata verirse diğerleri devam eder
 *   --rest     : RESTful adresi; verilmezse credentials.json biprwsUrl, o da yoksa http://<CMS sunucusu>:6405/biprws
 *   --scope    : all (varsayılan) = Public Folders + kişisel klasörler ("User Folders/<kullanıcı>/...") + Inbox
 *                ("User <kullanıcı>'s Inbox"); public = sadece Public Folders
 *   --include-temp : "~" ile başlayan sistem klasörleri (ör. ~WebIntelligence, otomatik kayıt) de alınsın
 *   --max-minutes N : iş N dakikayı geçince düzgünce durur (yazılanlar kalır, kalanlar sonraki çalıştırmada); gece
 *                penceresine sığmayan birikmiş iş birkaç geceye bölünür. Değişmiş raporlar yenilerden önce işlenir.
 *   --folder   : sadece bu klasörün altı (test için; silme adımı yapılmaz)
 *   --limit    : ilk N rapor (test için; silme adımı yapılmaz)
 *   --no-query : REST'e gitmeden sadece CMS: rapor x universe satırları, QUERY alanları boş
 *   --full     : değişmemiş raporlar da yeniden işlenir
 *   --apply    : verilmezse DRY-RUN — DB'ye yazılmaz, sadece reports\webidocuments_<HOST>_<zaman>.csv
 *   --force    : silinecek rapor mevcutların %10'unu geçse de sil
 *
 * Çıkış kodu: 0 = tüm ortamlar başarılı, 1 = kısmi (REST/DB hatası olan rapor, atlanan silme ya da hata veren ortam var),
 *             2 = hata (hiçbir ortam işlenemedi).
 */
public final class WebiDocumentsApp {

    private static final String USAGE = "Kullanım: WebiDocumentsApp <credentials.json> [--env HOST:6400 | all] [--rest URL]"
            + " [--scope all|public] [--include-temp] [--max-minutes N] [--folder \"/Public Folders/...\"] [--limit N] [--no-query] [--full] [--table SEMA.TABLO] [--apply] [--force]";

    /** Art arda bu kadar raporda REST hatası olursa (sunucu düşmüş olabilir) ortam durdurulur. */
    private static final int MAX_CONSECUTIVE_REST_FAIL = 20;
    /** Art arda bu kadar raporda DB hatası olursa ortam durdurulur. */
    private static final int MAX_CONSECUTIVE_DB_FAIL = 5;
    /** REST oturumu bu kadar raporda bir yenilenir (oturum süresi / açık doküman sınırı birikmesin). */
    private static final int RENEW_EVERY_DOCS = 1000;
    /** REST bağlantı testinde denenecek rapor sayısı. */
    private static final int PROBE_DOCS = 5;
    /** Silinecek rapor mevcutların bu oranını geçerse --force olmadan silinmez (liste eksik okunmuş olabilir). */
    private static final double MAX_DELETE_RATIO = 0.10;
    private static final int TOKEN_MINUTES = 12 * 60;
    private static final int TOKEN_LOGONS = 1000000;

    public static void main(String[] args) {
        int exitCode;
        RunLog log = null;
        try {
            Path base = Paths.get(System.getProperty("user.dir"));
            log = RunLog.open(base.resolve("logs"), "webidocuments");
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
        String envArg = null, restArg = null, folder = null, table = WebiDocumentsDao.DEFAULT_TABLE;
        int limit = 0, maxMinutes = 0;
        boolean apply = false, force = false, noQuery = false, full = false, personal = true, includeTemp = false;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("--apply".equalsIgnoreCase(a)) apply = true;
            else if ("--force".equalsIgnoreCase(a)) force = true;
            else if ("--no-query".equalsIgnoreCase(a)) noQuery = true;
            else if ("--full".equalsIgnoreCase(a)) full = true;
            else if ("--include-temp".equalsIgnoreCase(a)) includeTemp = true;
            else if ("--max-minutes".equalsIgnoreCase(a) && i + 1 < args.length) maxMinutes = Integer.parseInt(args[++i].trim());
            else if ("--scope".equalsIgnoreCase(a) && i + 1 < args.length) {
                String sc = args[++i].trim();
                if ("public".equalsIgnoreCase(sc)) personal = false;
                else if ("all".equalsIgnoreCase(sc)) personal = true;
                else {
                    log.error("--scope all ya da public olmalı: " + sc);
                    return 2;
                }
            }
            else if ("--env".equalsIgnoreCase(a) && i + 1 < args.length) envArg = args[++i];
            else if ("--rest".equalsIgnoreCase(a) && i + 1 < args.length) restArg = args[++i];
            else if ("--folder".equalsIgnoreCase(a) && i + 1 < args.length) folder = args[++i].trim();
            else if ("--table".equalsIgnoreCase(a) && i + 1 < args.length) table = args[++i].trim();
            else if ("--limit".equalsIgnoreCase(a) && i + 1 < args.length) limit = Integer.parseInt(args[++i].trim());
            else positional.add(a);
        }
        if (positional.size() != 1) {
            log.error(USAGE);
            log.error("1 parametre bekleniyordu, " + positional.size() + " geldi. Boşluk içeren değerleri \"tırnak\" içine alın:");
            for (int i = 0; i < positional.size(); i++) log.error("  [" + (i + 1) + "] " + positional.get(i));
            return 2;
        }
        WebiDocumentsDao dao = new WebiDocumentsDao(table);
        Date exportDate = new Date();
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss").format(exportDate);

        log.info("Başladı. Mod: " + (apply ? "APPLY (" + table + " yazılacak)" : "DRY-RUN (DB'ye yazılmayacak)")
                + (noQuery ? ", --no-query (sadece CMS)" : "") + (full ? ", --full (tüm raporlar yeniden)" : ""));
        if (folder != null) log.info("Klasör filtresi: " + folder);
        if (limit > 0) log.info("Limit: ilk " + limit + " rapor");
        if (limit > 0 || folder != null) log.info("--limit / --folder: liste eksik olacağı için silme adımı yapılmayacak.");
        log.info("Log: " + log.getPath());

        Opts o = new Opts();
        o.base = base;
        o.credentials = Paths.get(positional.get(0));
        o.restArg = restArg;
        o.folder = folder;
        o.limit = limit;
        o.apply = apply;
        o.force = force;
        o.noQuery = noQuery;
        o.full = full;
        o.personal = personal;
        o.includeTemp = includeTemp;
        o.deadline = maxMinutes > 0 ? System.currentTimeMillis() + maxMinutes * 60000L : 0;
        if (maxMinutes > 0) log.info("Zaman sınırı: " + maxMinutes + " dk (" + new SimpleDateFormat("dd.MM.yyyy HH:mm").format(new Date(o.deadline)) + ")");
        o.table = table;
        o.dao = dao;
        o.exportDate = exportDate;
        o.stamp = stamp;
        o.config = AppConfig.load(o.credentials);

        // ---- Ortamlar: --env all -> hepsi sırayla; --env HOST:6400 -> o; verilmezse tek ortam varsa o
        List<BoEnvironment> envs = new ArrayList<>();
        if ("all".equalsIgnoreCase(envArg == null ? "" : envArg.trim())) {
            envs.addAll(o.config.getEnvironments());
        } else {
            BoEnvironment env = BoLogon.pickEnvironment(o.config, envArg);
            if (env == null) {
                log.error("Ortam seçilemedi. credentials.json'daki ortamlar: " + BoLogon.cmsList(o.config)
                        + ". --env HOST:6400 ya da hepsi için --env all verin.");
                return 2;
            }
            envs.add(env);
        }
        log.info("Ortamlar (" + envs.size() + "): " + envs);

        o.sbox = new SboxCredentialProvider(
                o.config.getSboxEndpoint(), o.config.getSboxUsername(), o.config.getSboxPassword());
        // DB: --apply'da yazmak için, dry-run'da karşılaştırma (yeni / değişmiş / silinecek) için okunur
        try {
            o.dbCredential = o.sbox.get(o.config.getDbTarget());
        } catch (Exception e) {
            if (apply) throw e;
            log.warn("DB kimlik bilgisi alınamadı, dry-run'da tüm raporlar yeni sayılacak: " + RunLog.describe(e));
        }

        // ---- Ortam ortam: biri hata verirse diğerleri devam eder
        Map<String, Integer> results = new java.util.LinkedHashMap<>();
        for (int i = 0; i < envs.size(); i++) {
            BoEnvironment env = envs.get(i);
            log.info("========== Ortam " + (i + 1) + "/" + envs.size() + ": " + env.getCms() + " ==========");
            if (o.timeUp()) {
                log.warn("[" + env.getCms() + "] zaman sınırı doldu, ortam bu çalıştırmada atlandı (sonraki çalıştırmada işlenir)");
                results.put(env.getCms(), 1);
                continue;
            }
            int code;
            try {
                code = runEnv(o, env, log);
            } catch (Throwable t) {
                log.error("[" + env.getCms() + "] ortam işlenemedi, sonraki ortama geçiliyor", t);
                code = 2;
            }
            results.put(env.getCms(), code);
            log.info("[" + env.getCms() + "] bitti, sonuç: " + describeCode(code));
        }

        log.info("========== Özet ==========");
        int ok = 0, failed = 0;
        for (Map.Entry<String, Integer> e : results.entrySet()) {
            log.info("  " + e.getKey() + " : " + describeCode(e.getValue()));
            if (e.getValue() == 0) ok++;
            if (e.getValue() == 2) failed++;
        }
        if (ok == results.size()) return 0;
        if (failed == results.size()) return 2;
        return 1;
    }

    static String describeCode(int code) {
        return code == 0 ? "BASARILI (0)" : code == 1 ? "KISMI (1)" : "HATA (2)";
    }

    /** Ortamlar arasında ortak ayarlar. */
    private static final class Opts {
        Path base, credentials;
        String restArg, folder, table, stamp;
        int limit;
        boolean apply, force, noQuery, full, personal, includeTemp;
        long deadline;   // 0: sınır yok

        boolean timeUp() { return deadline > 0 && System.currentTimeMillis() >= deadline; }
        WebiDocumentsDao dao;
        Date exportDate;
        AppConfig config;
        SboxCredentialProvider sbox;
        Credential dbCredential;
    }

    /** Tek bir ortam: DB durumu -> CMS listesi -> plan -> rapor rapor REST + DB + CSV -> silme. */
    private static int runEnv(Opts o, BoEnvironment env, RunLog log) throws Exception {
        String cms = env.getCms();
        String system = systemName(cms);   // DB'deki SYSTEM: portsuz (eski uygulamayla aynı), ör. WBO42GMP03
        Credential boCredential = o.sbox.get(env.getSbox());

        try (Db db = o.dbCredential == null ? null : new Db(o.config.getDbJdbcUrl(), o.dbCredential)) {
            // ---- 1) DB'deki mevcut durum (uzun işten ÖNCE: tablo / yetki hatası erken çıksın)
            Map<String, SyncPlan.DbState> existing = new HashMap<>();
            long rowId = 0;
            if (db != null) {
                try {
                    log.info("DB kolon tipleri: " + o.dao.detectColumns(db.get()));
                    // Önceki sürüm SYSTEM'i portlu yazmıştı (WBO42GMP03:6400): portsuza taşı (bir kerelik)
                    String stateSystem = system;
                    if (!system.equals(cms)) {
                        int legacy = o.dao.count(db.get(), cms);
                        if (legacy > 0 && o.apply) {
                            String how = o.dao.migrateSystem(db.get(), cms, system);
                            log.info("SYSTEM " + cms + " -> " + system + ": " + legacy + " satır taşındı (" + how + ").");
                        } else if (legacy > 0) {
                            stateSystem = cms;
                            log.info("DRY-RUN: SYSTEM=" + cms + " olan " + legacy + " satır --apply ile " + system
                                    + " olarak taşınacak; plan bu satırlara göre hesaplandı.");
                        }
                    }
                    WebiDocumentsDao.LoadInfo info = new WebiDocumentsDao.LoadInfo();
                    existing = o.dao.loadState(db.get(), stateSystem, info);
                    rowId = info.maxRowId;
                    String forcedPattern = System.getProperty("bo.dateFormat");
                    if (forcedPattern != null) o.dao.setDatePattern(forcedPattern.trim());
                    log.info("DB: " + o.table + " içinde SYSTEM=" + system + " için mevcut rapor: " + existing.size()
                            + " (" + info.rows + " satır), en büyük ROW_ID: " + info.maxRowId);
                    if (o.dao.isChar("UPDATED_TIME")) {
                        log.info("Tarih kolonları metin: örnek UPDATED_TIME = \"" + info.sampleDate + "\", yazma biçimi: "
                                + o.dao.getDatePattern() + (forcedPattern != null ? " (-Dbo.dateFormat)" : ""));
                    }
                    if (info.fractionDates > 0) {
                        log.info(info.fractionDates + " satırda tarih saniye kesirli (ilk sürümden); bu raporlar kesirsiz"
                                + " biçimde yeniden yazılacak (bir kerelik).");
                    }
                    if (info.unparsedDates > 0) {
                        log.warn(info.unparsedDates + " satırda UPDATED_TIME okunamadı (örnek: \"" + info.unparsedSample
                                + "\"); bu raporlar yeniden yazılacak. Biçim bildirilirse eklenebilir.");
                    }
                } catch (SQLException e) {
                    if (o.apply) throw e;
                    log.warn("DB okunamadı, dry-run'da tüm raporlar yeni sayılacak: " + RunLog.describe(e));
                    existing = new HashMap<>();
                }
            }

            try (BoSession session = BoLogon.logonWithRetry(cms, boCredential, log)) {
                log.info("[" + cms + "] Bağlanıldı.");
                CmsWebiReader reader = new CmsWebiReader(session.getInfoStore(), log);

                // ---- 2) CMS listesi
                CmsFolderPaths folders = reader.loadFolders(o.personal, o.includeTemp);
                log.info("Klasör sayısı: " + folders.size());
                List<WebiDocument> docs = reader.listDocuments(folders, o.folder);
                if (o.limit > 0 && docs.size() > o.limit) docs = new ArrayList<>(docs.subList(0, o.limit));
                log.info("CMS'teki Webi raporu (" + (o.personal ? "Public Folders + kişisel klasörler + Inbox"
                        : "Public Folders") + (o.includeTemp ? ", ~ klasörler dahil" : "") + "): " + docs.size());
                if (docs.isEmpty()) {
                    log.error("Hiç rapor bulunamadı. DB'ye dokunulmadı.");
                    return 2;
                }

                // ---- 3) Plan
                boolean listIsFull = o.folder == null && o.limit <= 0;
                SyncPlan plan = SyncPlan.build(docs, existing, o.full, listIsFull);
                log.info("Plan: " + plan);
                List<WebiDocument> work = new ArrayList<>();
                List<WebiDocument> pathWork = new ArrayList<>();   // sadece yolu değişenler: REST'e gidilmez
                List<WebiDocument> newWork = new ArrayList<>();
                for (Map.Entry<WebiDocument, SyncPlan.Action> e : plan.actions.entrySet()) {
                    if (e.getValue() == SyncPlan.Action.PATH_CHANGED) pathWork.add(e.getKey());
                    else if (e.getValue() == SyncPlan.Action.NEW) newWork.add(e.getKey());
                    else if (e.getValue() != SyncPlan.Action.UNCHANGED) work.add(e.getKey());
                }
                // Önce tablodaki mevcut raporlar (değişmiş / tekrar), sonra yeniler: zaman sınırında mevcut veri güncel kalır
                work.addAll(newWork);

                Path csvPath = o.base.resolve("reports").resolve("webidocuments_" + fileSafe(cms) + "_" + o.stamp + ".csv");
                try (CsvOut csv = new CsvOut(csvPath, system, o.exportDate)) {
                    log.info("CSV (rapor rapor yazılıyor): " + csvPath);

                    // ---- 3b) Sadece yolu değişen raporlar: PATH güncellenir, REST'e gidilmez
                    int pathUpdated = 0, pathFailed = 0;
                    for (WebiDocument d : pathWork) {
                        String old = existing.get(d.cuid) == null ? null : existing.get(d.cuid).path;
                        String note = "eski yol: " + (WebiDocumentsDao.PATH_MIXED.equals(old) ? "(satirlarda farkli)" : old);
                        if (o.apply) {
                            try {
                                updatePath(o, db, system, d);
                                pathUpdated++;
                                csv.doc("PATH_CHANGED", d, note);
                            } catch (SQLException e) {
                                pathFailed++;
                                csv.doc("FAILED", d, note + " | DB: " + RunLog.describe(e));
                                log.error("[" + d.cuid + "] " + d.name + " yolu güncellenemedi", e);
                            }
                        } else {
                            csv.doc("PATH_CHANGED", d, note);
                        }
                    }
                    if (!pathWork.isEmpty()) {
                        log.info("Yolu değişen rapor: " + pathWork.size() + (o.apply ? " (güncellenen " + pathUpdated
                                + ", hata " + pathFailed + (o.dao.isUpdateDenied() ? "; UPDATE yetkisi yok, INSERT+DELETE ile" : "")
                                + ")" : " (DRY-RUN: güncellenmedi)"));
                    }

                    // ---- 4) REST bağlantısı (işlenecek rapor varsa)
                    WebiRestClient rest = null;
                    String restMode = null;
                    if (!o.noQuery && !work.isEmpty()) {
                        String[] mode = new String[1];
                        List<Integer> probe = new ArrayList<>();
                        for (int i = 0; i < Math.min(PROBE_DOCS, work.size()); i++) probe.add(work.get(i).id);
                        rest = openRest(o, cms, session.getEnterpriseSession(), boCredential, probe, mode, log);
                        if (rest == null) return 2;
                        restMode = mode[0];
                    }

                    // ---- 5) Rapor rapor: REST -> kapat -> veri kaynağı -> DB (COMMIT) -> CSV
                    // Universe'ler baştan önbelleğe: döngü sırasında CMS'e sadece universe dışı kaynaklar için gidilir
                    Map<Integer, String[]> dsCache = new HashMap<>();
                    try {
                        dsCache.putAll(reader.loadUniverses());
                        log.info("Universe listesi önbelleğe alındı: " + dsCache.size());
                    } catch (Exception e) {
                        log.warn("Universe listesi baştan okunamadı, rapor rapor sorulacak: " + RunLog.describe(e));
                    }
                    boolean[] cmsDown = {false};
                    int deferred = 0;
                    int done = 0, written = 0, writtenRows = 0, kept = 0, dbFailed = 0, restFailed = 0;
                    int restStreak = 0, dbStreak = 0, retryOk = 0, docErrors = 0;
                    boolean timeUp = false;
                    boolean aborted = false;
                    long started = System.currentTimeMillis();
                    try {
                        for (WebiDocument d : work) {
                            if (o.timeUp()) {
                                timeUp = true;
                                log.warn("Zaman sınırı doldu: " + (work.size() - done) + " rapor sonraki çalıştırmaya kaldı"
                                        + " (yazılanlar DB'de; kalanlar yine yeni / değişmiş görünecek).");
                                break;
                            }
                            done++;
                            SyncPlan.Action action = plan.actions.get(d);
                            List<WebiDocumentRow> rows;
                            if (rest == null) {
                                rows = buildRows(d, null, null);
                            } else {
                                String restError = null;
                                boolean docError = false;
                                List<WebiRestClient.DataProvider> dps = null;
                                if (done > 1 && (done - 1) % RENEW_EVERY_DOCS == 0) {
                                    renewQuietly(rest, "düzenli yenileme (" + RENEW_EVERY_DOCS + " raporda bir)", log);
                                }
                                try {
                                    dps = rest.dataProviders(d.id);
                                    restStreak = 0;
                                } catch (Exception first) {
                                    if (WebiRestClient.isDocumentError(first)) {
                                        // Raporun kendisi bozuk (ör. dosya deposunda yok): oturumla ilgisi yok, tekrar denenmez,
                                        // art arda hata sayacına da girmez (bozuk raporlar SI_ID sırasında yan yana gelebiliyor)
                                        docErrors++;
                                        docError = true;
                                        restError = RunLog.describe(first);
                                        log.warn("[" + d.cuid + "] " + d.name + " raporu sunucuda açılamıyor: " + restError);
                                    } else {
                                        // Oturum düşmüş / doküman sınırı dolmuş olabilir: yeni oturumla bir kez daha dene
                                        try {
                                            rest.closeDocument(d.id);    // eski oturumda açık kalmasın (hata beklenir, sessiz)
                                        } catch (Exception ignore) {
                                            // oturum düşmüşse kapatma da hata verir
                                        }
                                        renewQuietly(rest, "hata sonrası (" + RunLog.describe(first) + ")", log);
                                        try {
                                            dps = rest.dataProviders(d.id);
                                            restStreak = 0;
                                            retryOk++;
                                            log.info("[" + d.cuid + "] yeni oturumla okundu.");
                                        } catch (Exception e) {
                                            restError = RunLog.describe(e);
                                            if (WebiRestClient.isDocumentError(e)) {
                                                docErrors++;
                                                docError = true;
                                                log.warn("[" + d.cuid + "] " + d.name + " raporu sunucuda açılamıyor: " + restError);
                                            } else {
                                                restFailed++;
                                                restStreak++;
                                                log.error("[" + d.cuid + "] " + d.name + " sorguları okunamadı", e);
                                            }
                                        }
                                    }
                                } finally {
                                    // rapor hemen kapatılır; açılamayan (WIS 30951 / 30953) rapor zaten açık değil, kapatılmaz
                                    // (kapatma denemesi "does not exist" uyarısı üretiyordu)
                                    if (!docError) closeQuietly(rest, d.id, log);
                                }
                                if (restError == null) {
                                    rows = buildRows(d, dps, null);
                                } else if (docError) {
                                    // Dosyası depoda yok: işaretle yaz (yeni ya da mevcut fark etmez), her gün tekrar denenmesin
                                    rows = buildNoFileRows(d, restError);
                                } else if (action == SyncPlan.Action.NEW) {
                                    rows = buildRows(d, null, restError);   // yeni rapor: CMS universe bilgisiyle yaz, yarın tekrar denenir
                                } else {
                                    rows = null;                            // DB'de var: eski satırlar korunur, yarın tekrar denenir
                                    kept++;
                                    csv.doc("SKIPPED", d, "REST hatasi, DB'deki satirlar korundu: " + restError);
                                }
                                if (restStreak >= MAX_CONSECUTIVE_REST_FAIL) {
                                    log.error("Art arda " + restStreak + " raporda REST hatası: ortam durduruldu (RESTful sunucusu"
                                            + " düşmüş olabilir). Yazılanlar DB'de kaldı, silme adımı yapılmadı.");
                                    aborted = true;
                                }
                            }
                            if (rows != null && !resolveDataSources(reader, rows, dsCache, cmsDown, log)) {
                                // CMS bağlantısı yok, veri kaynağı adı çözülemedi: yazılmaz, sonraki çalıştırmada işlenir
                                // (yeni rapor yine NEW, değişmiş rapor yine CHANGED görünür; eski satırları korunur)
                                deferred++;
                                csv.doc("DEFERRED", d, "CMS baglantisi yok, veri kaynagi cozulemedi; sonraki calismada islenir");
                                rows = null;
                            }
                            if (rows != null) {
                                for (WebiDocumentRow r : rows) r.rowId = ++rowId;
                                String csvAction = action.name();
                                if (o.apply) {
                                    try {
                                        writeDocument(o, db, system, d, rows);
                                        written++;
                                        writtenRows += rows.size();
                                        dbStreak = 0;
                                    } catch (SQLException e) {
                                        dbFailed++;
                                        dbStreak++;
                                        csvAction = "FAILED";
                                        for (WebiDocumentRow r : rows) r.note = join(r.note, "DB: " + RunLog.describe(e));
                                        log.error("[" + d.cuid + "] " + d.name + " DB'ye yazılamadı", e);
                                        if (dbStreak >= MAX_CONSECUTIVE_DB_FAIL) {
                                            log.error("Art arda " + dbStreak + " raporda DB hatası: ortam durduruldu.");
                                            aborted = true;
                                        }
                                    }
                                }
                                csv.rows(csvAction, rows);
                            }
                            if (done % 100 == 0 || done == work.size() || aborted) {
                                long sec = (System.currentTimeMillis() - started) / 1000;
                                long eta = sec * (work.size() - done) / done;
                                log.info(String.format("Rapor: %d/%d, yazılan: %d, REST hatası: %d, DB hatası: %d,"
                                                + " geçen: %d dk, kalan tahmini: %d dk",
                                        done, work.size(), written, restFailed, dbFailed, sec / 60, eta / 60));
                            }
                            if (aborted) break;
                        }
                    } finally {
                        if (rest != null && MODE_REST.equals(restMode)) {
                            try {
                                rest.logoff();
                            } catch (Exception e) {
                                log.warn("REST logoff başarısız: " + RunLog.describe(e));
                            }
                        }
                    }

                    // ---- 6) CMS'te artık olmayanları sil
                    int deleted = 0;
                    boolean deleteSkipped = false;
                    if (aborted) {
                        log.warn("Ortam yarıda kesildi: silme adımı yapılmadı.");
                    } else if (!listIsFull) {
                        log.info("--limit / --folder: silme adımı yapılmadı.");
                    } else if (!plan.toDelete.isEmpty()) {
                        int n = plan.toDelete.size();
                        if (existing.size() >= 100 && n > existing.size() * MAX_DELETE_RATIO && !o.force) {
                            deleteSkipped = true;
                            log.error(String.format("Silinecek rapor çok fazla (%d / %d mevcut). Silinmedi; CSV'de DELETE_SKIPPED"
                                    + " satırlarını kontrol edin, doğruysa --force ile çalıştırın.", n, existing.size()));
                            for (String cuid : plan.toDelete) csv.deleted("DELETE_SKIPPED", cuid, "CMS listesinde yok");
                        } else if (o.apply) {
                            deleted = deleteDocuments(o, db, system, plan.toDelete);
                            for (String cuid : plan.toDelete) csv.deleted("DELETED", cuid, "CMS listesinde yok");
                            log.info("CMS'te artık olmayan " + n + " rapor DB'den silindi (" + deleted + " satır).");
                        } else {
                            for (String cuid : plan.toDelete) csv.deleted("DELETE", cuid, "CMS listesinde yok");
                            log.info("DRY-RUN: CMS'te artık olmayan " + n + " rapor silinecek.");
                        }
                    }

                    if (retryOk > 0) log.info("Yeni REST oturumuyla kurtarılan rapor: " + retryOk);
                    if (deferred > 0) {
                        log.warn("CMS bağlantısı koptuğu için ertelenen rapor: " + deferred + " (sonraki çalıştırmada işlenir)");
                    }
                    if (docErrors > 0) {
                        log.info("Açılamayan rapor (dosya yok / yedeğin aslı yok): " + docErrors + " (QUERY_NAME = '"
                                + WebiDocumentRow.NO_FILE_MARKER + "' / '" + WebiDocumentRow.NO_ORIGINAL_MARKER
                                + "'; rapor CMS'te değişmedikçe tekrar denenmez, işin sonucunu etkilemez)");
                    }
                    log.info(String.format("[%s] Sonuç: işlenen %d / %d, yazılan %d rapor (%d satır), yolu güncellenen %d,"
                                    + " değişmeyen %d, dosyası yok %d, REST hatası %d (DB'deki korunan %d), DB hatası %d,"
                                    + " silinen rapor %d%s",
                            cms, done, work.size(), written, writtenRows, pathUpdated, plan.count(SyncPlan.Action.UNCHANGED),
                            docErrors, restFailed, kept, dbFailed + pathFailed,
                            deleteSkipped ? 0 : (o.apply ? plan.toDelete.size() : 0),
                            o.apply ? "" : " (DRY-RUN: DB'ye yazılmadı)"));
                    if (aborted) return 2;
                    return restFailed > 0 || dbFailed > 0 || pathFailed > 0 || deferred > 0 || timeUp || deleteSkipped ? 1 : 0;
                }
            }
        }
    }

    /** RESTful adresi + token yöntemi seçimi ve bağlantı testi. Bağlanılamazsa null. */
    private static WebiRestClient openRest(Opts o, String cms, IEnterpriseSession es, Credential boCredential,
                                           List<Integer> probeDocIds, String[] modeOut, RunLog log) throws IOException {
        RestEndpointConfig rc = RestEndpointConfig.read(o.credentials, cms);
        String restUrl;
        String source;
        if (o.restArg != null) {
            restUrl = WebiRestClient.normalizeBaseUrl(o.restArg);
            source = "--rest";
        } else if (rc.restUrl != null) {
            restUrl = WebiRestClient.normalizeBaseUrl(rc.restUrl);
            source = "credentials.json " + rc.source;
        } else {
            restUrl = WebiRestClient.defaultBaseUrl(cms);
            source = "varsayılan, CMS sunucusu";
        }
        String forced = System.getProperty("bo.restToken") != null ? System.getProperty("bo.restToken") : rc.restToken;
        log.info("RESTful adresi: " + restUrl + " (" + source + ")"
                + (forced != null ? ", token yöntemi: " + forced : ", token yöntemleri sırayla denenecek"));
        WebiRestClient rest = connectRest(restUrl, forced, es, boCredential, probeDocIds, modeOut, log);
        if (rest == null) {
            log.error("RESTful'a hiçbir token yöntemiyle bağlanılamadı (" + restUrl + "). Ayrıntı yukarıda."
                    + " DB'ye dokunulmadı. Sadece CMS bilgisi için --no-query ile çalıştırabilirsiniz.");
            return null;
        }
        log.info("RESTful bağlantısı tamam: " + restUrl + " (token yöntemi: " + modeOut[0] + ")");
        return rest;
    }

    private static void renewQuietly(WebiRestClient rest, String why, RunLog log) {
        try {
            rest.renewSession();
            log.info("REST oturumu yenilendi: " + why);
        } catch (Exception e) {
            log.warn("REST oturumu yenilenemedi (" + why + "): " + RunLog.describe(e));
        }
    }

    private static void closeQuietly(WebiRestClient rest, int docId, RunLog log) {
        try {
            rest.closeDocument(docId);
        } catch (Exception e) {
            log.warn("[" + docId + "] doküman kapatılamadı: " + RunLog.describe(e));
        }
    }

    /** Raporun satırlarındaki veri kaynağı SI_ID'lerini CUID / ada çevirir (önbellekli; bilinmeyenler için tek CMS sorgusu). */
    /**
     * Satırlardaki veri kaynağı SI_ID'lerini CUID / ada çevirir (önce önbellek, bilinmeyenler için tek CMS sorgusu).
     * CMS hata verirse (ör. saatler sonra oturum düşmüş) false döner ve cmsDown işaretlenir: o andan sonra CMS'e hiç
     * gidilmez, önbellekte olmayan kaynağı olan raporlar ertelenir; önbellekte olanlar işlenmeye devam eder.
     */
    static boolean resolveDataSources(CmsWebiReader reader, List<WebiDocumentRow> rows, Map<Integer, String[]> cache,
                                      boolean[] cmsDown, RunLog log) {
        Set<Integer> unknown = new LinkedHashSet<>();
        for (WebiDocumentRow r : rows) {
            Integer id = parseId(r.dataSourceId);
            if (id != null && !cache.containsKey(id)) unknown.add(id);
        }
        if (!unknown.isEmpty()) {
            if (cmsDown[0]) return false;
            try {
                Map<Integer, String[]> found = reader.resolveDataSources(unknown);
                for (Integer id : unknown) cache.put(id, found.get(id));   // bulunamayan da (null) önbelleğe: tekrar sorulmasın
            } catch (Exception e) {
                cmsDown[0] = true;
                log.error("CMS bağlantısı koptu; bundan sonra veri kaynağı önbellekte olmayan raporlar ertelenecek"
                        + " (sonraki çalıştırmada işlenir), diğerleri devam ediyor", e);
                return false;
            }
        }
        for (WebiDocumentRow r : rows) {
            Integer id = parseId(r.dataSourceId);
            String[] info = id == null ? null : cache.get(id);
            if (info != null) {
                r.dataSourceCuid = info[0];
                r.dataSourceName = info[1];
                if (r.dataSourceType == null) r.dataSourceType = info[2];
            } else if (r.dataSourceId != null) {
                r.note = join(r.note, "veri kaynagi CMS'te bulunamadi: " + r.dataSourceId);
            }
        }
        return true;
    }

    /** Bağlantı koptuysa bir kez yeniden bağlanıp tekrar dener. */
    private static void writeDocument(Opts o, Db db, String cms, WebiDocument d, List<WebiDocumentRow> rows)
            throws SQLException {
        try {
            o.dao.replaceDocument(db.get(), cms, d.cuid, o.exportDate, rows);
        } catch (SQLException e) {
            db.reset();
            o.dao.replaceDocument(db.get(), cms, d.cuid, o.exportDate, rows);
        }
    }

    /** Bağlantı koptuysa bir kez yeniden bağlanıp tekrar dener. */
    private static void updatePath(Opts o, Db db, String system, WebiDocument d) throws SQLException {
        try {
            o.dao.updatePath(db.get(), system, d.cuid, d.path);
        } catch (SQLException e) {
            db.reset();
            o.dao.updatePath(db.get(), system, d.cuid, d.path);
        }
    }

    private static int deleteDocuments(Opts o, Db db, String cms, List<String> cuids) throws SQLException {
        try {
            return o.dao.deleteDocuments(db.get(), cms, cuids);
        } catch (SQLException e) {
            db.reset();
            return o.dao.deleteDocuments(db.get(), cms, cuids);
        }
    }

    /** Uzun işte kopabilecek DB bağlantısı: get() gerekirse yeniden bağlanır. */
    private static final class Db implements AutoCloseable {
        private final String url;
        private final Credential cred;
        private Connection c;

        Db(String url, Credential cred) {
            this.url = url;
            this.cred = cred;
        }

        Connection get() throws SQLException {
            if (c == null) c = DriverManager.getConnection(url, cred.getUsername(), cred.getPassword());
            return c;
        }

        void reset() {
            close();
        }

        @Override
        public void close() {
            if (c != null) {
                try { c.close(); } catch (SQLException ignore) { /* kapanırken hata önemsiz */ }
                c = null;
            }
        }
    }

    /** DB'ye yazılan SYSTEM: CMS adresinden port atılır ("WBO42GMP03:6400" -> "WBO42GMP03"). */
    static String systemName(String cms) {
        return cms.trim().replaceFirst(":\\d+$", "");
    }

    /** "HOST:6400" -> "HOST_6400" (dosya adı için). */
    static String fileSafe(String s) {
        return s.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** Açılamayan rapor (WIS 30951 / 30953): CMS universe bilgisiyle satırlar, QUERY_NAME işaretli, DURUM NO_FILE. */
    static List<WebiDocumentRow> buildNoFileRows(WebiDocument d, String restError) {
        List<WebiDocumentRow> rows = buildRows(d, null, restError);
        String marker = WebiDocumentRow.markerFor(restError);
        for (WebiDocumentRow r : rows) {
            r.status = WebiDocumentRow.S_NO_FILE;
            r.queryName = marker;
        }
        return rows;
    }

    /**
     * REST'ten gelen sorgulardan satırlar. providers null ise (REST hatası / --no-query) CMS'teki universe'lerden:
     * universe başına bir satır, QUERY alanları boş. Sorgusu / universe'ü olmayan rapor yine tek satır olarak yazılır.
     */

    static List<WebiDocumentRow> buildRows(WebiDocument d, List<WebiRestClient.DataProvider> providers, String restError) {
        List<WebiDocumentRow> out = new ArrayList<>();
        if (providers != null) {
            for (WebiRestClient.DataProvider p : providers) {
                WebiDocumentRow r = new WebiDocumentRow(d, WebiDocumentRow.S_QUERY);
                r.queryId = p.id;
                r.queryName = p.name;
                r.dataSourceId = p.dataSourceId;
                r.dataSourceType = p.dataSourceType;
                out.add(r);
            }
            if (out.isEmpty()) out.add(new WebiDocumentRow(d, WebiDocumentRow.S_NO_QUERY));
            return out;
        }
        String status = restError == null ? WebiDocumentRow.S_CMS_ONLY : WebiDocumentRow.S_REST_FAILED;
        for (Integer id : d.universeIds) {
            WebiDocumentRow r = new WebiDocumentRow(d, status);
            r.dataSourceId = String.valueOf(id);
            r.note = restError;
            out.add(r);
        }
        if (out.isEmpty()) {
            WebiDocumentRow r = new WebiDocumentRow(d, status);
            r.note = restError;
            out.add(r);
        }
        return out;
    }

    static final String MODE_LOGON = "logon";           // CMS oturumundan createLogonToken
    static final String MODE_SERIALIZED = "serialized"; // CMS oturumunun serialize hali
    static final String MODE_REST = "rest";             // REST'in kendi logon'u (/logon/long), +1 oturum

    /**
     * Token yöntemlerini sırayla dener; ilk PROBE_DOCS rapordan en az biri için dataproviders çağrısı başarılı olan
     * yöntemi döner.
     * forced (-Dbo.restToken ya da credentials.json system.restToken) verilirse sadece o denenir. Hiçbiri olmazsa null.
     */
    private static WebiRestClient connectRest(String restUrl, String forced, IEnterpriseSession es, Credential cred,
                                              List<Integer> probeDocIds, String[] modeOut, RunLog log) {
        String[] modes = forced != null ? new String[]{forced.trim().toLowerCase()}
                : new String[]{MODE_LOGON, MODE_SERIALIZED, MODE_REST};
        for (String mode : modes) {
            WebiRestClient client = null;
            try {
                WebiRestClient.TokenSource src;
                if (MODE_LOGON.equals(mode)) {
                    src = () -> es.getLogonTokenMgr().createLogonToken("", TOKEN_MINUTES, TOKEN_LOGONS);
                } else if (MODE_SERIALIZED.equals(mode)) {
                    src = es::getSerializedSession;
                } else if (MODE_REST.equals(mode)) {
                    src = () -> WebiRestClient.restLogon(restUrl, cred.getUsername(), cred.getPassword(), BoLogon.AUTH_TYPE);
                } else {
                    log.error("Bilinmeyen bo.restToken değeri: " + mode + " (logon / serialized / rest)");
                    return null;
                }
                client = new WebiRestClient(restUrl, src);
                client.setOwnsSession(MODE_REST.equals(mode));
                // Tek rapor kendi içinde hatalı olabilir: ilk birkaç rapordan biri okunabiliyorsa yöntem çalışıyor sayılır
                Exception last = null;
                for (Integer id : probeDocIds) {
                    try {
                        client.dataProviders(id);
                        last = null;
                        break;
                    } catch (Exception e) {
                        last = e;
                    } finally {
                        try {
                            client.closeDocument(id);
                        } catch (Exception ignore) {
                            // kapatma hatası bağlantı testini bozmasın
                        }
                    }
                }
                if (last != null) throw last;
                modeOut[0] = mode;
                return client;
            } catch (Exception e) {
                log.warn("REST token yöntemi '" + mode + "' çalışmadı: " + RunLog.describe(e));
                if (client != null && MODE_REST.equals(mode)) {
                    try { client.logoff(); } catch (Exception ignore) { /* zaten hata var */ }
                }
            }
        }
        return null;
    }

    static Integer parseId(String s) {
        if (s == null) return null;
        try {
            return Integer.valueOf(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String join(String a, String b) {
        return a == null || a.isEmpty() ? b : a + " | " + b;
    }
}
