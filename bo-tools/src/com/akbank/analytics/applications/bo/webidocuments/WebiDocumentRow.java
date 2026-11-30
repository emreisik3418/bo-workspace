package com.akbank.analytics.applications.bo.webidocuments;

/** Tablodaki bir satır: bir raporun bir sorgusu (data provider). */
final class WebiDocumentRow {

    // CSV'deki DURUM değerleri (DB'ye yazılmaz)
    static final String S_QUERY = "QUERY";             // REST'ten sorgu okundu
    static final String S_NO_QUERY = "NO_QUERY";       // REST okundu ama raporda sorgu yok
    static final String S_CMS_ONLY = "CMS_ONLY";       // --no-query: sorgu bilgisi istenmedi, universe CMS'ten
    static final String S_REST_FAILED = "REST_FAILED"; // REST hata verdi, universe CMS'ten
    static final String S_NO_FILE = "NO_FILE";         // rapor açılamıyor (WIS 30951 / 30953), universe CMS'ten

    /**
     * Dosyası depoda olmayan raporların QUERY_NAME işareti (ASCII). Bu işaretli satırlar "sorgusu boş" sayılmaz:
     * rapor her gün tekrar denenmez, sadece CMS'te değişirse (UPDATED_TIME) ya da --full ile yeniden denenir.
     */
    static final String NO_FILE_MARKER = "FILE NOT FOUND (WIS 30951)";
    /** Yedek rapor, asıl raporu silinmiş (WIS 30953): "This backup document can't be opened because it requires the
     *  original document that can't be found". İşlemi NO_FILE_MARKER ile aynı. */
    static final String NO_ORIGINAL_MARKER = "ORIGINAL NOT FOUND (WIS 30953)";

    /** REST hata metnine göre işaret. */
    static String markerFor(String error) {
        return error != null && error.contains("WIS 30953") ? NO_ORIGINAL_MARKER : NO_FILE_MARKER;
    }

    final WebiDocument doc;
    String status;
    long rowId;
    String queryId;
    String queryName;
    String dataSourceId;      // SI_ID (CSV için)
    String dataSourceType;    // unx / unv / ... (CSV için)
    String dataSourceCuid;
    String dataSourceName;
    String note;

    WebiDocumentRow(WebiDocument doc, String status) {
        this.doc = doc;
        this.status = status;
    }
}
