# Universe context dökümü (UniverseContextApp + UNV "contexts")

Universe'lerin data foundation **context**'lerini Excel'de açılan CSV'ye döker; `--joins` ile her context'teki
**join**'leri de.
**Sadece okur**: universe açılır, hiçbir şey kaydedilmez / yayınlanmaz, DB'ye yazılmaz.

| Tür | Uygulama | Nerede |
|---|---|---|
| UNX | `UniverseContextApp` (SL SDK) | bu repo, `bo-tools` → paket `universecontext` |
| UNV | `UnvObjectMapping contexts` (Designer COM) | `universe-object-mapping` reposu, `unv-csharp` |

İki çıktı **aynı kolonları** kullanır; UNV ile dönüştürülmüş UNX'i Excel'de yan yana koyup karşılaştırabilirsiniz.

## Çıktı kolonları
**Varsayılan** (her context tek satır):

`TUR;UNIVERSE_YOL;UNIVERSE_CUID;CONTEXT;CONTEXT_ACIKLAMA;NOT`

- `UNIVERSE_YOL`: `/Universes/AKBANK/.../Ad.unx` (UNV için `.unv`).
- Context'i olmayan ve okunamayan universe'ler `NOT` kolonunda açıklamayla tek satır olarak yazılır
  (`context yok (N join)`, `OKUNAMADI: <adım> adımında hata: ...`); listeden sessizce düşmezler.

**`--joins` ile** (her context'teki her join bir satır):

`TUR;UNIVERSE_YOL;UNIVERSE_CUID;CONTEXT;CONTEXT_ACIKLAMA;JOIN_DURUMU;JOIN_IFADESI;KARDINALITE;TABLOLAR;NOT`

- `JOIN_DURUMU`:
  - UNX: `INCLUDED` / `EXCLUDED` (context'te açıkça listelenenler) ve `NEUTRAL` (data foundation'da olup context'te
    hiç listelenmeyenler). Her context için data foundation'daki **tüm** join'ler yazılır.
  - UNV: sadece `INCLUDED` (Designer'da context = içine alınmış join listesi; excluded / neutral kavramı yok).
  - Karşılaştırırken Excel'de `JOIN_DURUMU = INCLUDED` filtreleyin.
- `KARDINALITE`: UNX'te `1-N` biçimi (SDK adı tanınmazsa olduğu gibi); UNV'de Designer'ın verdiği değer (sayı olabilir).
- `TABLOLAR`: join ifadesinden çıkarılan tablolar (`A.X = B.Y` → `A, B`; `ŞEMA.TABLO.KOLON` → `ŞEMA.TABLO`).
  İfadeden çıkarıldığı için `@Prompt`, fonksiyon vb. içeren karmaşık join'lerde eksik/fazla olabilir; asıl kaynak `JOIN_IFADESI`.

## UNX: UniverseContextApp
**Main class:** `com.akbank.analytics.applications.bo.universecontext.UniverseContextApp`
(Run Configuration'ı Ctrl+D ile kopyalayın, main class ve argümanları değiştirin). Toplu: `run_universe_context.bat`.
```
<credentials.json> [--env HOST:6400] [--folder /Universes/AKBANK] [--universe metin] [--joins]
```
- `--folder`: sadece bu klasör ve altı. Önce kökten aranır (`AKBANK` = `/Universes/AKBANK`); bulunamazsa klasör adı /
  yol parçası ağacın herhangi bir yerinde aranır (`UNX_ODS` → `/Universes/AKBANK/UNX_ODS`) ve eşleşen klasörler
  log'a yazılır. Klasör adının tamamı yazılmalı (`ODS`, `UNX_ODS`'u bulmaz). UNV `contexts` modunda da aynı kural.
- `--universe`: sadece adında bu metin geçenler.
- Her universe retrieve edilir (`work\retrieve\ctx_*`, iş bitince silinir): yüzlerce universe uzun sürer → **mesai sonrası**.
  İlk denemeyi `--universe` ile tek universe'te yapın.
- Çıktı: `work\reports\universe_context_unx_<zaman>.csv`, log: `work\logs\universe_context_*.log`.
- SDK: `DataFoundation.getContexts()`, `Context.getIncludedJoins()` / `getExcludedJoins()`, `DataFoundation.getJoins()`,
  `SQLJoin.getExpression()` / `getCardinality()` (SAP SL SDK kılavuzunda belgeli). Context adı / açıklaması yansıma
  (reflection) ile okunur: SDK sürümünde yoksa boş kalır, derleme hatası vermez. **Gerçek SDK'da çalıştı (2026-12-23,
  context başına tek satır).** `--joins` gerçek SDK'da henüz denenmedi.
- Yol kurulurken "Universes" adlı klasörde durulur: bazı ortamlarda kök, 95'in altında ayrı bir "Universes" klasör
  nesnesi; eklenirse `/Universes/Universes/...` olur ve retrieve SLS 10003 "not found in the repository" verir.

## UNV: UnvObjectMapping contexts
`universe-object-mapping` reposunda, `unv-csharp`'a eklenen mod (Visual Studio: Release | x86 → Rebuild):
```
UnvObjectMapping.exe contexts <credentials.json> [--env HOST:6400] [--folder AKBANK\ALT] [--universe metin] [--joins]
```
- credentials.json'da birden fazla ortam varsa `--env` zorunlu. `--folder` "Universes" kökü hariç yazılır (`/` veya `\`).
- Designer donarsa 10 dk sonra sonlandırılır; her hatadan sonra ve her 50 universe'te yeniden başlatılır (`run` ile aynı).
  Designer etkileşimli oturum ister (oturum açıkken çalıştırın).
- Çıktı: `reports\universe_context_unv_<zaman>.csv`, log: `logs\context_unv_*.log`.
- Designer COM: `Universe.Contexts` → `Context.Name / Description / Joins` → `Join.Expression / Cardinality`
  (geç bağlama; özellik yoksa boş kalır). **Gerçek Designer'da henüz doğrulanmadı; burada C# derlenemedi**
  (sadece sözdizimi kontrol edildi).
