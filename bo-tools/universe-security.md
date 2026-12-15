# Universe yetki atama (UniverseSecurityApp)

Excel listesindeki universe'lere (**UNX ve UNV**) **CMC > Universes > (universe) > User Security** karşılığı yetki verir:
her satırdaki **grubu** universe'e principal olarak ekler ve **hazır access level**'ı atar.
Sadece ekler: mevcut principal'lar, access level'lar, advanced rights ve inheritance olduğu gibi kalır.

## Dosyalar (`src/com/akbank/analytics/applications/bo/universesecurity/`)
| Dosya | İçerik |
|---|---|
| `UniverseSecurityApp.java` | Ana sınıf: liste → CMS'ten grup / access level / universe ağacı → plan + yedek CSV → (--apply) ekle → doğrula |
| `AssignmentList.java` | Liste okuma (CSV / TAB'lı txt, UTF-8 veya Windows-1254 otomatik) |
| `UniverseRef.java` | Universe değeri: CMS yolu veya CUID, yol normalleştirme |
| `UniverseTree.java` | CMS'teki universe klasör ağacı, yol / CUID ile arama |
| `SecurityOps.java` | SDK güvenlik çağrıları (`ISecurityInfo2`, `IExplicitPrincipals`, `IExplicitRoles`) — sadece burada |

**Main class:** `com.akbank.analytics.applications.bo.universesecurity.UniverseSecurityApp`
(VM options ve working directory için bkz. `README.md`). Toplu çalıştırma: `run_universe_security.bat`.

## Liste dosyası
Excel'de 3 kolon: **UNIVERSE | GRUP | ACCESS_LEVEL**. Başlık satırı olabilir (2. hücrede "grup"/"group" geçiyorsa atlanır).

| UNIVERSE | GRUP | ACCESS_LEVEL |
|---|---|---|
| /Universes/AKBANK/Risk/Kredi.unx | Risk Analistleri | Universe Kullanım |
| AKBANK\Satis | Satış Ekibi | |
| AZx3KqLm9PqRsTuVwXyZ01 | 4512 | 12 |

- Kaydetme: Excel → Farklı Kaydet → **CSV (noktalı virgülle ayrılmış)** veya **CSV UTF-8**. Ya da hücreleri kopyalayıp
  Not Defteri'ne yapıştırıp `.txt` kaydedin (TAB ayraçlı olur). Türkçe karakterler her üç durumda da doğru okunur.
- **UNIVERSE**: CMS yolu (`/Universes/...`, `Universes/` yazmak isteğe bağlı, `\` de olur), universe **CUID**'i
  veya **SI_ID**'si (sadece rakam). Yol önce birebir, bulunamazsa büyük/küçük harf duyarsız aranır.
  - UNX (`SI_KIND='DSL.Universe'`) ve UNV (`SI_KIND='Universe'`) ikisi de aranır.
  - Yolun sonunda `.unx` varsa sadece UNX, `.unv` varsa sadece UNV; uzantı yoksa hangisi varsa.
  - Dönüştürme sonrası aynı klasörde **aynı adla hem UNV hem UNX** varsa uzantısız yol `UNIVERSE_AMBIGUOUS` olur:
    `.unx` yazın ya da CUID kullanın.
- **GRUP**: CMC'deki grup adı, grubun **CUID**'i veya **SI_ID**'si.
- **ACCESS_LEVEL**: CMC > Access Levels'taki ad, **CUID** veya **SI_ID**. Boşsa `--access-level` ile verilen kullanılır
  (`--access-level` de ad / CUID / SI_ID olabilir).
- Arama sırası (grup / access level): sadece rakamsa önce SI_ID; sonra CUID; sonra ad (birebir, yoksa büyük/küçük harf
  duyarsız). Raporda eşleşen nesnenin CMS'teki adı `GRUP_CMS_AD` / `ACCESS_LEVEL_CMS_AD` kolonlarında görünür:
  ID/CUID ile çalışırken dry-run'da bu kolonları mutlaka kontrol edin.
- **Ortamlar arası dikkat:** SI_ID'ler her ortamda farklıdır; **prod'daki** SI_ID'leri kullanın (CMC > Properties).
  CUID'ler ancak nesne Promotion Management / LCM ile taşındıysa dev ve prod'da aynıdır. Universe'ler IDT'den prod'a
  ayrıca yayınlandıysa CUID'leri farklıdır; emin değilseniz yol kullanın ya da CUID'leri prod'dan alın.
- Bir universe'e birden fazla grup için ayrı satırlar yazın. Aynı satır iki kez yazılmışsa bir kez işlenir.

## Parametreler
```
<credentials.json> <liste.csv|txt> [--env HOST:6400] [--access-level Ad] [--apply]
```
- `--env`: credentials.json'da birden fazla ortam varsa zorunlu (**prod CMS'i seçtiğinizden emin olun**).
- `--access-level`: ACCESS_LEVEL kolonu boş satırlar için varsayılan.
- `--apply`: **verilmezse DRY-RUN**, CMS'te hiçbir şey değişmez.

## Çıktılar
- `reports\universe_security_<zaman>.csv`: satır satır plan / sonuç
  (`DURUM;SATIR;UNIVERSE_LISTE;UNIVERSE_YOL;UNIVERSE_CUID;UNIVERSE_SI_ID;GRUP_LISTE;GRUP_ID;GRUP_CMS_AD;`
  `ACCESS_LEVEL_LISTE;ACCESS_LEVEL_ID;ACCESS_LEVEL_CMS_AD;NOT`).
- `reports\universe_security_backup_<zaman>.csv`: listedeki universe'lerin **çalıştırma öncesi** açık yetkileri
  (principal + access level). Advanced rights burada yer almaz; uygulama onlara zaten dokunmaz.
- `logs\universe_security_*.log`

**Durumlar:** `ADD` (dry-run'da eklenecek), `ALREADY_ASSIGNED` (grup bu access level ile zaten var, dokunulmadı),
`UNIVERSE_NOT_FOUND`, `UNIVERSE_AMBIGUOUS` (aynı yolda birden fazla universe — CUID ile yazın),
`DUPLICATE` (başka satırla aynı universe + grup + access level), `GROUP_NOT_FOUND`, `GROUP_AMBIGUOUS`, `ACCESS_LEVEL_NOT_FOUND`, `ACCESS_LEVEL_AMBIGUOUS`, `INVALID_LINE`,
`READ_FAILED` (universe'ün güvenlik bilgisi okunamadı), `ADDED` (kaydedildi ve tekrar okununca görüldü),
`FAILED` (kaydedilemedi), `VERIFY_FAILED` (kaydedildi ama tekrar okununca görülmedi).
`NOT` kolonunda "grubun bu universe'te başka access level'ı var" uyarısı çıkabilir: eski access level silinmez, yenisi eklenir.

## Önerilen akış
1. Listeden 2-3 universe'lük bir **pilot** dosyası hazırlayın; dry-run çalıştırın, CSV'de `NOT_FOUND` satırlarına bakın.
2. Pilotu `--apply` ile çalıştırın; CMC'de o universe'lerin **User Security** ekranından grubun ve access level'ın
   geldiğini gözle kontrol edin.
3. Tam listeyi önce dry-run, sonra `--apply` ile çalıştırın (tercihen mesai sonrası).
4. Tekrar çalıştırmak güvenlidir: atanmış olanlar `ALREADY_ASSIGNED` olur.

**Geri alma:** Uygulama sadece ekler. Gerekirse sonuç CSV'sindeki `ADDED` satırları, eklenen (universe, grup, access level)
listesidir; bunlar CMC'den kaldırılabilir (istenirse ayrı bir `--remove` modu eklenebilir).

## SDK notu
Güvenlik çağrıları SAP'nin Enterprise Java SDK örnekleriyle (KBA 1677657, 1502907) aynı kalıpta:
`obj.getSecurityInfo2().getExplicitPrincipals()` → `add(grupId)` → `getRoles().add(accessLevelId)` → `infoStore.commit(objs)`.
Arayüzlerin paket adı `com.crystaldecisions.sdk.occa.infostore` varsayıldı; **gerçek SDK'da henüz doğrulanmadı**.
IntelliJ import hatası verirse Alt+Enter ile doğru paketi seçin; imza farkı çıkarsa yalnız `SecurityOps.java` değişir.
Access level'lar `CI_SYSTEMOBJECTS` → `SI_KIND='CustomRole'` ile aranır (hazır "View" vb. dahil).

---

# Universe yetki dökümü (UniverseSecurityExportApp)

Ortamdaki universe'lerin (UNX + UNV) ve universe klasörlerinin **CMC > User Security** bilgisini Excel'de açılan
CSV'ye döker. **Sadece okur**, CMS'te hiçbir şey değişmez (dry-run / `--apply` yok).

**Main class:** `com.akbank.analytics.applications.bo.universesecurity.UniverseSecurityExportApp`
(aynı paket; Run Configuration'ı Ctrl+D ile kopyalayıp main class ve argümanları değiştirin).
Toplu çalıştırma: `run_universe_security_export.bat`.

## Parametreler
```
<credentials.json> [--env HOST:6400] [--folder /Universes/AKBANK] [--no-folders] [--explicit-only]
```
- `--env`: credentials.json'da birden fazla ortam varsa zorunlu.
- `--folder`: sadece bu klasör ve altındakiler (`AKBANK`, `/Universes/AKBANK`, `AKBANK\Risk` hepsi olur).
- `--no-folders`: klasör satırlarını yazmaz, sadece universe'ler.
- `--explicit-only`: miras (inherited) satırlarını yazmaz, sadece nesnelerin kendi açık yetkileri.

## Çıktı
`reports\universe_security_export_<zaman>.csv` (UTF-8 BOM, `;` ayraç; Excel'de çift tıklayınca açılır):

`TUR;YOL;AD;SI_ID;CUID;YETKI;KAYNAK_YOL;PRINCIPAL_TUR;PRINCIPAL_ID;PRINCIPAL_AD;PRINCIPAL_CUID;ACCESS_LEVEL_ID;ACCESS_LEVEL_AD;ACCESS_LEVEL_CUID;NOT`

- Atama listesine dönüştürme: `CUID` + `PRINCIPAL_CUID` + `ACCESS_LEVEL_CUID` (ya da `SI_ID` + `PRINCIPAL_ID` +
  `ACCESS_LEVEL_ID`) kolonları sırayla UNIVERSE / GRUP / ACCESS_LEVEL olur. SI_ID'ler ortama özeldir; CUID'ler nesne
  Promotion Management ile taşındıysa ortamlar arasında aynıdır. Sadece `TUR` UNX/UNV ve `PRINCIPAL_TUR` UserGroup
  satırları atanabilir.

- Her satır: bir nesneye etki eden bir principal + access level. Bir principal'ın iki access level'ı varsa iki satır.
- `YETKI`: `ACIK` (nesnenin kendisine verilmiş) veya `MIRAS` (üst klasörden geliyor); `KAYNAK_YOL`: yetkinin verildiği yer.
  Her nesnede önce kendi yetkileri, sonra en yakın üst klasörden köke (`/Universes`) doğru miras olanlar gelir.
- `TUR`: `UNX`, `UNV` veya `Folder`. Satırlar yola göre sıralı: klasör, hemen altında içindekiler.
- `PRINCIPAL_TUR`: `UserGroup`, `User` vb.
- `NOT`: `yetki yok (ne açık ne miras)`, `sadece advanced rights` (access level yok, özel haklar var) veya `OKUNAMADI: ...`.

**Miras (inherited) yetkiler:** CMC'deki User Security ekranı gibi, her nesnenin altına yolundaki üst klasörlerin
açık yetkileri `MIRAS` olarak yazılır (`--folder` ile kapsam daraltılsa da üst klasörler okunur). Bu bir hesaplamadır:
üst klasördeki yetkinin alt nesnelere geçtiği varsayılır (BO varsayılanı). Bir nesnede / principal'da mirasın
kapatıldığı ya da advanced rights'ın "sadece bu nesne" kapsamıyla verildiği durumlar ayırt edilmez; böyle yerlerde CMC
daha az satır gösterebilir. Advanced rights'ın tek tek hangi hakları içerdiği yazılmaz.

Bu döküm, `UniverseSecurityApp`'in kullandığı okuma kodunu (`SecurityOps.explicitAccessLevels`) gerçek SDK'da
risksiz denemenin de yoludur: önce birkaç universe için döküm alıp CMC ile karşılaştırın.

