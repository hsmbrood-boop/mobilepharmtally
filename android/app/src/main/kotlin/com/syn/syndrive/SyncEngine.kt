package com.syn.syndrive

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * 원드라이브 → 폰 단방향 동기화 엔진.
 * Graph delta API로 변경분만 받고, 파일은 병렬(6개 동시)로 다운로드한다.
 *
 * 저장은 SAF 가 아니라 일반 파일 경로(java.io.File)로 직접 쓴다. 앱이 "모든 파일
 * 접근(MANAGE_EXTERNAL_STORAGE)" 권한을 갖고 있으므로 가능하며, 삼성 등에서 SAF
 * 폴더 선택이 막히는 문제를 피한다. PharmTally 도 같은 경로를 dart:io 로 읽는다.
 */
class SyncEngine(
    private val context: Context,
    private val prefs: Prefs,
    private val auth: AuthManager,
) {
    private val http = Http.client

    class Summary {
        var downloaded = 0
        var skipped = 0
        var failed = 0
        /** 이번 동기화로 새로 내려받은 .xlsx 파일 이름들 (PharmTally 새 매출 알림용) */
        val newExcelFiles = ArrayList<String>()
        /** 원드라이브가 알려줬지만 저장 위치를 알 수 없어 받지 못한 항목 수 */
        var unresolved = 0
        override fun toString() = "내려받음 ${downloaded}개, 건너뜀 $skipped, 실패 $failed" +
            if (unresolved > 0) ", 위치불명 $unresolved" else ""
    }

    /**
     * @param forceFull true 면 변경분(delta)이 아니라 폴더 전체를 확인한다. 사용자가 앱을
     *   열거나 새로고침/지금 동기화를 눌렀을 때 쓴다 — 그 순간 빠진 파일이 있으면 반드시
     *   채워지도록.
     *
     * 동기화는 앱 전체에서 한 번에 하나만 돈다(syncLock). 예전에는 자동 동기화와 앱
     * 실행 시 동기화가 동시에 돌 수 있었고, 둘이 같은 새 파일을 같은 임시 파일로 받다가
     * 늦게 끝난 쪽이 완성된 파일을 지우고 실패하면 "받았음" 표시만 남고 파일은 없는
     * 상태가 될 수 있었다.
     */
    suspend fun sync(forceFull: Boolean = false, log: (String) -> Unit): Summary =
        syncLock.withLock { syncLocked(forceFull, log) }

    private suspend fun syncLocked(forceFull: Boolean, log: (String) -> Unit): Summary = withContext(Dispatchers.IO) {
        val remotePath = prefs.remotePath.trim().trim('/')
        if (remotePath.isEmpty()) throw IOException("원드라이브 폴더 경로를 입력하세요")
        val localPath = prefs.localDirPath?.trim()
        if (localPath.isNullOrEmpty()) throw IOException("폰 저장 폴더를 먼저 지정하세요")
        val localRoot = File(localPath)
        if (!localRoot.exists() && !localRoot.mkdirs()) {
            throw IOException("폴더를 만들 수 없습니다: $localPath\n(설정에서 '모든 파일 접근'을 켰는지 확인하세요)")
        }
        if (!localRoot.isDirectory) throw IOException("폴더가 아닙니다: $localPath")

        val token = auth.getValidAccessToken()
        val fileMap = loadFileMap()
        val summary = Summary()

        // 안전망: 약 1시간에 한 번(그리고 엔진이 바뀐 직후 한 번)은 변경분(delta)이 아니라
        // 폴더 전체를 다시 훑는다. delta 에서 어떤 이유로든 항목을 놓쳤더라도 다음 전체
        // 확인 때 빠진 파일이 채워진다. 이미 있는 같은 크기 파일은 다시 받지 않는다.
        val nowMs = System.currentTimeMillis()
        if (forceFull || prefs.engineVersion != ENGINE_VERSION ||
            nowMs - prefs.lastFullScanAt > FULL_SCAN_INTERVAL_MS
        ) {
            prefs.deltaLink = null
        }

        // 동기화 루트 폴더의 id. delta 항목에 parentReference.path 가 빠져 오는 경우
        // (원드라이브 백엔드에 따라 생략됨) 부모 id 로 저장 위치를 계산하는 데 쓴다.
        val rootId = runCatching {
            graphGet(
                "https://graph.microsoft.com/v1.0/me/drive/root:/${encodePath(remotePath)}?\$select=id",
                token
            ).optString("id")
        }.getOrDefault("")

        // deltaLink가 없으면 첫 전체 열거 → 이미 있는 파일은 크기 비교로 재다운로드를 피한다
        val isInitial = prefs.deltaLink == null
        var url = prefs.deltaLink
            ?: "https://graph.microsoft.com/v1.0/me/drive/root:/${encodePath(remotePath)}:/delta"
        var newDeltaLink: String? = null

        // 1) delta 전체 페이지를 먼저 수집
        val items = ArrayList<JSONObject>()
        while (true) {
            val resp = graphGet(url, token)
            val page = resp.optJSONArray("value")
            if (page != null) for (i in 0 until page.length()) items.add(page.getJSONObject(i))
            url = if (resp.has("@odata.nextLink")) resp.getString("@odata.nextLink") else {
                newDeltaLink = resp.optString("@odata.deltaLink").ifEmpty { null }
                break
            }
        }

        // 2) 폴더 생성
        for (item in items) {
            if (item.has("deleted") || !item.has("folder")) continue
            if (item.optString("id") == rootId) continue // 동기화 루트 폴더 자신
            val rel = resolveRel(item, remotePath, rootId, fileMap) ?: continue
            File(localRoot, rel).mkdirs()
            fileMap.put(item.getString("id"), rel)
        }

        // 3) 삭제된 항목 — 폰은 백업 역할이므로 로컬 파일은 절대 지우지 않는다.
        // 원드라이브에서 지워져도 폰 쪽 사본은 그대로 남긴다. id 매핑만 정리.
        // (과거에 삭제 동기화가 켜져 있어서, "삭제 후 재생성"으로 저장된 파일을
        // 같은 배치에서 받자마자 지워버리는 사고가 있었음 — 2026-07-02 파일.)
        for (item in items) {
            if (item.has("deleted")) fileMap.remove(item.getString("id"))
        }

        // 4) 파일 병렬 다운로드 (동시 6개)
        val fileItems = items.filter { !it.has("deleted") && it.has("file") }
        val semaphore = Semaphore(6)
        coroutineScope {
            fileItems.map { item ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val name = item.optString("name")
                        val rel = synchronized(fileMap) {
                            resolveRel(item, remotePath, rootId, fileMap)
                        }
                        if (rel == null) {
                            // 예전에는 여기서 아무 표시 없이 버려져 "내려받음 0개"로만
                            // 보였다. 이제는 세어서 결과에 드러낸다.
                            synchronized(summary) { summary.unresolved++ }
                            Log.w(TAG, "위치불명 항목: $name parent=${item.optJSONObject("parentReference")}")
                            return@withPermit
                        }
                        try {
                            val done = downloadFile(item, token, localRoot, rel, isInitial)
                            synchronized(summary) {
                                if (done) summary.downloaded++ else summary.skipped++
                                // 새로 내려받은 엑셀만 PharmTally 알림 대상으로 모은다
                                // (OneDrive/Excel 임시 잠금 파일 `~$...` 제외)
                                if (done && name.endsWith(".xlsx", true) && !name.startsWith("~")) {
                                    summary.newExcelFiles.add(name)
                                }
                            }
                            if (done) log("다운로드: $rel")
                            synchronized(fileMap) { fileMap.put(item.getString("id"), rel) }
                        } catch (e: Exception) {
                            synchronized(summary) { summary.failed++ }
                            log("실패: $rel — ${e.message}")
                        }
                    }
                }
            }.awaitAll()
        }

        saveFileMap(fileMap)
        // 실패한 파일이 있으면 deltaLink를 갱신하지 않아 다음 동기화 때 다시 시도된다
        if (summary.failed == 0 && newDeltaLink != null) prefs.deltaLink = newDeltaLink
        if (isInitial && summary.failed == 0) {
            prefs.lastFullScanAt = nowMs
            prefs.engineVersion = ENGINE_VERSION
        }
        Log.i(
            TAG,
            "sync 끝: 전체확인=$isInitial 항목=${items.size} 파일=${fileItems.size} " +
                "경로없음=${fileItems.count { it.optJSONObject("parentReference")?.optString("path").isNullOrEmpty() }} → $summary"
        )
        summary
    }

    /**
     * 항목을 저장할 상대 경로. 먼저 parentReference.path 로 계산하고, path 가 없으면
     * 부모 폴더 id(동기화 루트 또는 이미 알고 있는 하위 폴더)로 계산한다.
     */
    private fun resolveRel(item: JSONObject, remotePath: String, rootId: String, fileMap: JSONObject): String? {
        val name = item.optString("name")
        if (name.isEmpty()) return null
        relativePath(item, remotePath, name)?.let { return it }
        val parentId = item.optJSONObject("parentReference")?.optString("id").orEmpty()
        if (parentId.isEmpty()) return null
        if (rootId.isNotEmpty() && parentId == rootId) return name
        val parentRel = fileMap.optString(parentId)
        return if (parentRel.isNotEmpty()) "$parentRel/$name" else null
    }

    /**
     * parentReference.path("/drive/root:/Documents/Sync/sub")에서
     * 동기화 루트 기준 상대 경로("sub/파일명")를 계산한다.
     */
    private fun relativePath(item: JSONObject, remotePath: String, name: String): String? {
        if (name.isEmpty()) return null
        val parent = item.optJSONObject("parentReference") ?: return null
        val raw = parent.optString("path")
        if (!raw.contains("root:")) return null
        val decoded = Uri.decode(raw.substringAfter("root:")).trim('/')
        if (!decoded.startsWith(remotePath, ignoreCase = true)) return null
        val sub = decoded.substring(remotePath.length).trim('/')
        return if (sub.isEmpty()) name else "$sub/$name"
    }

    /** @return true = 실제 다운로드함, false = 동일 파일이 이미 있어 건너뜀 */
    private fun downloadFile(
        item: JSONObject,
        token: String,
        localRoot: File,
        rel: String,
        isInitial: Boolean,
    ): Boolean {
        val target = File(localRoot, rel)

        // 전체 확인 때만: 같은 크기이고, 원드라이브 쪽 수정 시각 이후에 받은 파일이 이미
        // 있으면 그대로 둔다 (재다운로드 방지). 받은 뒤에 원드라이브에서 다시 수정된
        // 파일은 크기가 같아도 새로 받는다.
        if (isInitial && target.exists()) {
            val size = item.optLong("size", -1L)
            val remoteModifiedMs = runCatching {
                java.time.Instant.parse(item.optString("lastModifiedDateTime")).toEpochMilli()
            }.getOrDefault(0L)
            if (size >= 0 && target.length() == size && target.lastModified() >= remoteModifiedMs) {
                return false
            }
        }

        target.parentFile?.mkdirs()

        val downloadUrl = item.optString("@microsoft.graph.downloadUrl")
        val req = if (downloadUrl.isNotEmpty()) {
            Request.Builder().url(downloadUrl).build() // 사전 인증된 임시 URL — 헤더 불필요
        } else {
            Request.Builder()
                .url("https://graph.microsoft.com/v1.0/me/drive/items/${item.getString("id")}/content")
                .header("Authorization", "Bearer $token")
                .build()
        }

        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("응답 본문 없음")
            // 임시 파일에 받은 뒤 교체 — 중간에 실패해도 깨진 파일이 남지 않게.
            val tmp = File(target.parentFile, ".${target.name}.part")
            body.byteStream().use { input ->
                tmp.outputStream().use { out -> input.copyTo(out) }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                // rename 실패 시(드묾) 직접 복사로 폴백
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
        return true
    }

    private fun graphGet(url: String, token: String): JSONObject {
        val req = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string() ?: ""
            if (!resp.isSuccessful) {
                if (resp.code == 404) throw IOException("원드라이브에서 폴더를 찾을 수 없습니다: ${prefs.remotePath}")
                // deltaLink가 만료된 경우(410) 처음부터 다시
                if (resp.code == 410) {
                    prefs.deltaLink = null
                    throw IOException("동기화 상태가 만료됐습니다. 다시 동기화를 실행하세요.")
                }
                throw IOException("Graph API 오류 ${resp.code}: ${text.take(200)}")
            }
            return JSONObject(text)
        }
    }

    private fun encodePath(path: String): String =
        path.split('/').joinToString("/") { Uri.encode(it) }

    // ── 파일 id → 상대경로 매핑 ────────────────────────────────────────────

    private val mapFile: File get() = File(context.filesDir, "filemap.json")

    private fun loadFileMap(): JSONObject =
        runCatching { JSONObject(mapFile.readText()) }.getOrElse { JSONObject() }

    private fun saveFileMap(map: JSONObject) {
        mapFile.writeText(map.toString())
    }

    companion object {
        private const val TAG = "SynDrive"
        /** 앱 전체에서 동기화가 한 번에 하나만 돌게 하는 잠금. */
        private val syncLock = Mutex()
        /** 엔진 동작이 바뀔 때 올린다 → 업데이트 후 첫 동기화에서 폴더 전체를 다시 확인. */
        private const val ENGINE_VERSION = 2
        /** 전체 확인 간격. 1시간 이상 주기로 쓰면 사실상 매번 전체 확인이 된다. */
        private const val FULL_SCAN_INTERVAL_MS = 55L * 60 * 1000
    }
}
