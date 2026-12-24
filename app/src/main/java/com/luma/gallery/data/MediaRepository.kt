package com.luma.gallery.data

import android.Manifest
import android.content.ContentUris
import android.database.ContentObserver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.TextUtils
import androidx.core.content.ContextCompat
import com.luma.gallery.model.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList

class AlbumRef(
    val key: String,
    val name: String,
    val count: Int,
    val cover: MediaItem?,
    val isUser: Boolean,
    val userAlbumId: Long,
    val folderId: Long = 0L
) {
    /** 系统相册（MediaStore bucket）：内容由手机存储实时决定，Luma 只能记录它的应用内归属 */
    val isBucket: Boolean get() = key.startsWith("bucket:")

    /** 私密文件夹里承载「单独放进去的照片/视频」的虚拟相册 */
    val isVirtual: Boolean get() = isVaultMediaKey(key)
}

/** 文件夹在界面上的展示信息 */
class FolderRef(
    val id: Long,
    val name: String,
    val albumCount: Int,
    val folderCount: Int,
    val cover: MediaItem?,
    /** 「按真实路径存到相册列表」的文件夹：这个目录下直接有多少个媒体 */
    val mediaCount: Int = 0,
    /** 只有「还没登记成文件夹的真实子目录」才有值：真实相对路径 */
    val path: String = ""
)

class MediaRepository private constructor(private val app: Context) {

    @Volatile
    var items: List<MediaItem> = emptyList()
        private set

    private val byId = HashMap<Long, MediaItem>()

    val userAlbums: MutableList<UserAlbum> = mutableListOf()
    val folders: MutableList<AlbumFolder> = mutableListOf()

    /** 系统相册在应用内的归档标签：key = "bucket:<id>" */
    private val bucketTags = HashMap<String, BucketTag>()

    /** 私密文件夹：密码、指纹开关与单独放进去的媒体 id */
    val vault: VaultState = VaultState()

    private val membership = HashMap<Long, MutableSet<Long>>()   // mediaId -> albumIds
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** 私密内容的缓存，任何一次隐藏关系变化都要清掉 */
    @Volatile
    private var hiddenCache: Set<Long>? = null

    @Volatile
    private var visibleCache: List<MediaItem>? = null

    /** [hiddenCount] 的结果；私密关系变化时清空 */
    @Volatile
    private var hiddenCountCache: Int? = null

    /** [diskOnlyCount] 的结果；索引一换就作废（只依赖 items，跟私密关系无关） */
    @Volatile
    private var diskOnlyCache: Int? = null

    private val vaultFolderStub = AlbumFolder(VAULT_FOLDER_ID, VAULT_NAME, 0L, 0L)
    private val decoyFolderStub = AlbumFolder(VAULT_DECOY_FOLDER_ID, VAULT_NAME, 0L, 0L)

    val isReady: Boolean get() = items.isNotEmpty()

    companion object {
        /** `/storage/XXXX-XXXX/`、`/storage/emulated/0/` 这类卷前缀 */
        private val VOLUME_PREFIX = Regex("^/?storage/[^/]+/(.*)$")

        /** 存储根判定：以前每次调用都现场 new 两个 Regex，编译一次比匹配本身还贵 */
        private val STORAGE_VOLUME = Regex("^/storage/[^/]+$")
        private val STORAGE_EMULATED = Regex("^/storage/emulated/\\d+$")

        /** 扫盘补条目时认的扩展名（与 Nomedia / DiskIndex 保持一致） */
        private val IMAGE_EXT =
            setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "bmp", "gif")
        private val VIDEO_EXT =
            setOf("mp4", "mkv", "webm", "3gp", "mov", "avi", "m4v")

        /** 打开私密时一次最多补多少条：只是兜底，正常情况下远达不到 */
        private const val VAULT_SYNC_LIMIT = 30000

        /** 整盘目录扫描的复用窗口：连续进出私密不必每次都重扫 */
        private const val DISK_SCAN_TTL_MS = 90_000L

        @Volatile
        private var inst: MediaRepository? = null

        fun get(ctx: Context): MediaRepository =
            inst ?: synchronized(this) { inst ?: MediaRepository(ctx.applicationContext).also { inst = it } }
    }

    init {
        userAlbums.addAll(LumaStore.loadAlbums(app))
        folders.addAll(LumaStore.loadFolders(app))
        LumaStore.loadBucketTags(app).forEach { bucketTags[it.key] = it }
        VaultStore.load(app).let {
            vault.salt = it.salt
            vault.hash = it.hash
            // 诱饵密码与诱饵里的媒体必须一起读回来。
            // 之前这几行漏了：进程重启后内存里 decoyHash 是空的，
            // 于是「诱骗密码输进去提示密码错误」，下一次保存密码还会把
            // 磁盘上的诱饵记录整个抹掉。
            vault.decoySalt = it.decoySalt
            vault.decoyHash = it.decoyHash
            vault.biometric = it.biometric
            vault.mediaIds.addAll(it.mediaIds)
            vault.decoyMediaIds.addAll(it.decoyMediaIds)
            vault.mediaFolder.putAll(it.mediaFolder)
        }
        // 兜底：父文件夹不存在时归到根目录，避免出现看不见的孤儿文件夹。
        // 私密文件夹是虚拟节点，不在 folders 里——以前这里没排除它，
        // 于是「移到私密文件夹」的文件夹每次重启都被当成孤儿扔回根目录，
        // 表现就是「重启后私密里找不到它，明文里又冒出来了」。
        val ids = folders.map { it.id }.toHashSet()
        folders.forEach {
            if (it.parentId != 0L && !isVaultFolder(it.parentId) && !ids.contains(it.parentId)) {
                it.parentId = 0L
            }
        }
        sanitizeFolders()
        rebuildMembership()
        ensureObserving()
        // 真隐藏的关系存在另一个文件里（RealVault 的清单），搬进/还原之后
        // 必须把私密相关的缓存作废并重画，否则界面还按搬走之前的列表显示。
        RealVault.addListener {
            invalidateVaultCaches()
            notifyChanged()
        }
        // 真隐藏的清单在后台读：主线程只拿到空集合，读完后重画一次补上，启动不会卡
        RealVault.warmUp(app) {
            invalidateVaultCaches()
            notifyChanged()
        }
    }

    private fun sanitizeFolders() {
        val ids = folders.map { it.id }.toHashSet()
        // 私密文件夹是应用内置的虚拟文件夹，不在 folders 里，但必须是合法的归属目标
        fun valid(folderId: Long) = folderId == 0L || isVaultFolder(folderId) || ids.contains(folderId)
        userAlbums.forEach { if (!valid(it.folderId)) it.folderId = 0L }
        bucketTags.values.forEach { if (!valid(it.folderId)) it.folderId = 0L }
    }

    fun addListener(l: () -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    fun notifyChanged() {
        dataVersion++
        // 批量操作（一次移动/删除十几个相册）里先把通知攒着，见 [batched]
        if (batchDepth > 0) {
            batchDirty = true
            return
        }
        listeners.forEach { runCatching { it() } }
    }

    private var batchDepth = 0
    private var batchDirty = false
    private var batchPersist = false

    /**
     * 批量改数据：中间不重画、不落盘，结束时统一来一次。
     *
     * 一次移动 / 删除 N 个相册，以前是 N 次 `notifyChanged()` + N 次 `persistAlbums()`。
     * 每次通知都会让主界面把几千条媒体重新过滤、排序、分组、重绑一遍——
     * 十来个相册就要连画十几次，界面上看就是「点一下卡住好几秒」。
     */
    fun <T> batched(block: () -> T): T {
        batchDepth++
        if (batchDepth == 1) {
            batchDirty = false
            batchPersist = false
        }
        try {
            return block()
        } finally {
            batchDepth--
            if (batchDepth == 0) {
                /*
                 * 落盘和通知各只做一次。
                 *
                 * persistAlbums() 自己会 notifyChanged()，以前这里先调它、
                 * 再因为 batchDirty 又通知一次 —— 一批操作结束后界面被完整重画两遍。
                 * 现在有落盘就让落盘那条路径负责通知，没有才走纯通知。
                 */
                if (batchPersist) {
                    batchPersist = false
                    batchDirty = false
                    persistAlbums()
                } else if (batchDirty) {
                    batchDirty = false
                    notifyChanged()
                }
            }
        }
    }

    /**
     * 数据版本号：每次媒体库/相册发生变化都 +1。
     * 界面在 onStart 里拿它和自己记的值比一下，就知道「离开这段时间有没有变过」，
     * 变了才重画——这样导出视频之后回到主页，网格能自动带上新文件。
     */
    @Volatile
    var dataVersion: Long = 0L
        private set

    /**
     * 后台把媒体库重扫一遍。
     *
     * 导出视频、保存图片之后，文件已经写进 MediaStore，但 Luma 自己那份索引还是旧的——
     * 用户回到网格看不到刚导出的东西，只能手动下拉刷新。
     * 这里开一个和界面生命周期无关的协程去扫，扫完通知监听者重画；
     * 就算用户这时候已经退出编辑页回到主页，也能无感地看到新文件。
     */
    fun refreshSoon() {
        libraryDirty = true
        bgScope.launch {
            runCatching { refreshIfLibraryChanged(debounce = 120L) }
            libraryDirty = false
        }
    }
    /** 有没有「后台还没刷完」的改动，主界面回到前台时用它决定要不要重扫 */
    @Volatile
    var libraryDirty: Boolean = false
        private set

    private val bgScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
    )

    /** 同一时刻只允许一次重扫：并发扫描会把 IO 和内存抬到没有意义的水平 */
    private val refreshLock = Mutex()

    /** 上一次扫描结束时媒体库的轻量指纹，见 [lightSignature] */
    @Volatile
    private var lastLibrarySig: Long = -1L

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 合并连续通知：一次导出会连着来十几条 onChange，最终只扫一次 */
    private val observerTask = Runnable { refreshSoon() }

    private val mediaObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            mainHandler.removeCallbacks(observerTask)
            mainHandler.postDelayed(observerTask, 600L)
        }
    }

    @Volatile
    private var observing = false

    /** 注册时是否已经有读权限：没有权限时系统不投递事件，拿到权限后要重新注册一次 */
    @Volatile
    private var observingGranted = false

    /**
     * 开始监听媒体库变化。
     *
     * 有了它，在别处（相机、其他应用、USB 拷贝）新增/删除的照片也能自己出现在列表里，
     * 不用等用户下拉刷新。注册本身不需要读权限，没权限时系统不会投递事件，
     * 所以失败也无需处理；拿到权限后再调一次即可补上。
     */
    fun ensureObserving() {
        val granted = hasMediaPermission(app)
        // 已经按当前权限状态注册过就不重复注册
        if (observing && observingGranted == granted) return
        if (observing) {
            runCatching { app.contentResolver.unregisterContentObserver(mediaObserver) }
            observing = false
        }
        val r = app.contentResolver ?: return
        var ok = true
        ok = runCatching {
            r.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, mediaObserver)
        }.isSuccess && ok
        ok = runCatching {
            r.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, mediaObserver)
        }.isSuccess && ok
        observing = ok
        observingGranted = granted
    }

    /**
     * 按 id 取一条。
     *
     * 真隐藏优先：搬进私有库之后，索引里可能还留着一条 id 相同、但指向已不存在
     * 原文件的旧记录（真隐藏的稳定 id 就是从原路径哈希出来的，天然撞号）。
     * 先查私有库，才能保证打开大图/编辑器拿到的是真实的那份文件。
     */
    fun item(id: Long): MediaItem? = RealVault.item(app, id) ?: byId[id]

    /**
     * 真隐藏条目按 id 的索引。
     *
     * 文件夹计数（[folderRefs]）要一个一个按 id 找条目；清单是 LinkedHashMap，
     * 每次都线性扫一遍会变成 O(文件夹 × 条目)。这里缓存一份，清单变了就作废。
     */
    @Volatile
    private var realIdCache: Map<Long, MediaItem>? = null

    private fun realById(): Map<Long, MediaItem> {
        realIdCache?.let { return it }
        val out = HashMap<Long, MediaItem>(64)
        for (m in RealVault.mediaItems(app)) out[m.id] = m
        realIdCache = out
        return out
    }

    /**
     * 这个媒体在**私密树里**属于哪个相册：`user:12` / `bucket:34` / 空串。
     *
     * 只有「相册本身确实在私密里」才算——相机目录那种没被收进来的 bucket，
     * 给它挂个 albumKey 会让真隐藏之后凭空冒出一张相册卡。
     * 真隐藏把文件搬走后成员关系就断了，所以搬之前必须问一次并记进清单。
     */
    fun albumKeyOf(m: MediaItem): String {
        userAlbums.firstOrNull { it.mediaIds.contains(m.id) && inVaultTree(it.folderId) }
            ?.let { return "user:${it.id}" }
        if (m.bucketId != 0L) {
            val tag = bucketTags["bucket:${m.bucketId}"]
            if (tag != null && inVaultTree(tag.folderId)) return "bucket:${m.bucketId}"
        }
        return ""
    }

    fun itemsByIds(ids: Collection<Long>): List<MediaItem> = ids.mapNotNull { byId[it] }

    /**
     * 统一的列表查询：相册筛选 + 照片/视频筛选 + 排序。
     * 主界面与浏览页共用同一份规则，保证两边的顺序、范围完全一致。
     */
    fun query(albumKey: String?, tab: Int, sort: Int): List<MediaItem> {
        val list = if (albumKey != null) albumItems(albumKey) else visibleItems
        return arrange(list, tab, sort)
    }

    /**
     * 按「板块 + 排序」整理一份给定的媒体列表。
     *
     * 抽出来的原因：文件夹内部也要按同一套规则筛（只在这个文件夹里筛），
     * 如果两处各写一遍，迟早会出现「主界面按名称排、文件夹里按时间排」这种不一致。
     */
    fun arrange(list: List<MediaItem>, tab: Int, sort: Int): List<MediaItem> {
        val filtered = when (tab) {
            1 -> list.filter { !it.isVideo }
            2 -> list.filter { it.isVideo }
            else -> list
        }
        return when (sort) {
            // 索引本身就已经按时间排好（扫描、补回、合并都保持这个顺序），
            // 再 sort 一遍等于白白复制 + 比较几千次。先花 O(n) 确认，不成立才真排。
            1 -> if (isTimeAsc(filtered)) filtered else filtered.sortedBy { it.sortTime }
            2 -> filtered.sortedByDescending { it.size }
            // 3 = 按文件夹结构：先按真实相对路径排，同一个目录里再按时间新→旧
            3 -> filtered.sortedWith(
                compareBy<MediaItem> { it.path.ifBlank { it.bucketName }.trimEnd('/') }
                    .thenByDescending { it.sortTime }
            )
            // 4 = 按名称：中文按拼音、数字按数值，资源管理器那种排法
            4 -> filtered.sortedWith(Comparator { a, b ->
                val byName = NameOrder.compare(a.name, b.name)
                if (byName != 0) byName else b.sortTime.compareTo(a.sortTime)
            })
            else -> if (isTimeDesc(filtered)) filtered else filtered.sortedByDescending { it.sortTime }
        }
    }

    /** 是否已经是「时间新→旧」——绝大多数情况下成立，省掉一次全量排序 */
    private fun isTimeDesc(list: List<MediaItem>): Boolean {
        for (i in 1 until list.size) if (list[i - 1].sortTime < list[i].sortTime) return false
        return true
    }

    private fun isTimeAsc(list: List<MediaItem>): Boolean {
        for (i in 1 until list.size) if (list[i - 1].sortTime > list[i].sortTime) return false
        return true
    }

    // ---------------- 按文件夹结构浏览 ----------------

    private var pathRootCache: String? = null

    /**
     * 所有媒体路径的公共父目录（通常是 /storage/emulated/0）。
     * 用它把绝对路径裁成相对路径，界面里就不必显示一长串存储前缀。
     */
    private fun pathRoot(): String {
        pathRootCache?.let { return it }
        var root: String? = null
        for (m in items) {
            val p = m.path
            if (p.isBlank()) continue
            val dir = p.substringBeforeLast('/', "")
            if (dir.isEmpty()) continue
            val current = root
            root = if (current == null) dir else {
                val a = current.split('/')
                val b = dir.split('/')
                val sb = StringBuilder()
                var i = 0
                while (i < a.size && i < b.size && a[i].equals(b[i], ignoreCase = true)) {
                    if (a[i].isNotEmpty()) sb.append('/').append(a[i])
                    i++
                }
                sb.toString().ifEmpty { "/" }
            }
            if (root == "/") break
        }
        // 把根再往上提一层：如果所有照片都集中在 DCIM/Camera，
        // 首页应该先显示「Camera」这一层，点进去才看到照片，而不是直接铺满一屏图。
        var value = root ?: ""
        if (value.isNotEmpty() && !isStorageRoot(value)) {
            val parent = value.substringBeforeLast('/', "")
            if (parent.isNotEmpty()) value = parent
        }
        pathRootCache = value
        return value
    }

    /** /storage/emulated/0 这类设备存储根：不能再往上提，否则会把 DCIM 整层藏掉 */
    private fun isStorageRoot(dir: String): Boolean =
        dir == "/" ||
            STORAGE_VOLUME.matches(dir) ||
            STORAGE_EMULATED.matches(dir)

    /**
     * 去掉存储根前缀。**大小写不敏感**：手机存储本身不区分大小写，
     * 但 MediaStore 的 RELATIVE_PATH 会原样保留写入时的大小写，
     * 结果同一个目录可能同时存在 `Download` 和 `download` 两种写法。
     */
    private fun stripRoot(dir: String, root: String): String? {
        if (root.isEmpty() || root == "/") return dir.trimStart('/')
        if (dir.equals(root, ignoreCase = true)) return ""
        if (dir.length > root.length &&
            dir.regionMatches(0, root, 0, root.length, ignoreCase = true) &&
            dir[root.length] == '/'
        ) {
            return dir.substring(root.length + 1).trimEnd('/')
        }
        return null
    }

    /** 一个媒体文件所属的目录（相对路径）；没有路径信息时退回系统相册名 */
    fun dirOf(item: MediaItem): String {
        val p = item.path
        if (p.isBlank()) return item.bucketName.ifBlank { "其它" }
        val dir = p.substringBeforeLast('/')
        val root = pathRoot()
        val rel = stripRoot(dir, root)
        if (rel != null) return rel.ifBlank { item.bucketName }
        return dir.trimStart('/')
    }

    /** 目录分组的 key：统一小写，避免同一目录被拆成两条 */
    fun dirKey(path: String): String = path.lowercase(java.util.Locale.ROOT)

    /** 系统相册在手机里的真实目录（相对存储根，如 DCIM/Camera） */
    fun bucketDirPath(bucketId: Long): String {
        val m = items.firstOrNull { it.bucketId == bucketId } ?: return ""
        val p = m.path
        if (p.isBlank()) return m.bucketName
        val dir = p.substringBeforeLast('/')
        val root = pathRoot()
        val rel = stripRoot(dir, root)
        return when {
            rel == null -> dir.trimStart('/')
            rel.isEmpty() -> "/"
            else -> rel
        }
    }

    // ---------------- 私密文件夹（含诱饵沙箱） ----------------

    fun isVault(folderId: Long): Boolean = isVaultFolder(folderId)

    /**
     * 这个文件夹是否在私密文件夹**里面**（含子孙层）。
     *
     * 私密文件夹不是只能放媒体：把一个「从路径保存下来」的大文件夹移进去时，
     * 它下面可能还有好几层子文件夹。只看 `folderId == VAULT_FOLDER_ID` 的话，
     * 这些子文件夹和里面的相册会被当成普通内容，继续在相册页露出来。
     * 这里沿 parentId 往上找，命中私密就是私密的。
     */
    fun inVaultTree(folderId: Long): Boolean {
        if (folderId == 0L) return false
        var id = folderId
        var guard = 0
        while (guard++ < 64) {
            if (isVaultFolder(id)) return true
            id = folders.firstOrNull { it.id == id }?.parentId ?: 0L
            if (id == 0L) return false
        }
        return false
    }

    fun vaultConfigured(): Boolean = vault.configured

    /**
     * 私密里真的什么都没有了——按**记录**判断，不看当前索引。
     *
     * 「私密空了就把 .nomedia 全撤掉」这条收尾必须用记录来判：索引不完整的时候
     * （刚启动、媒体库刚把行摘掉、正在从磁盘补）`hiddenItems()` 会是空的，
     * 看起来就像私密已经被清空，于是把还在用的隐藏全部撤销——
     * 私密内容当场回到系统相册，下一次又得重新隐藏一遍。
     */
    fun vaultLooksEmpty(): Boolean {
        if (vault.mediaIds.isNotEmpty() || vault.decoyMediaIds.isNotEmpty()) return false
        if (vault.mediaFolder.isNotEmpty()) return false
        if (userAlbums.any { inVaultTree(it.folderId) }) return false
        if (bucketTags.values.any { inVaultTree(it.folderId) }) return false
        // 私密里手工建的子文件夹
        if (folders.any { !isVaultFolder(it.id) && inVaultTree(it.id) }) return false
        return true
    }

    /** 一条媒体是否落在某个真实目录（含子目录）下 */
    private fun itemUnderPath(m: MediaItem, forms: Collection<String>): Boolean {
        if (forms.isEmpty()) return false
        return dirFormsOf(m).any { d ->
            forms.any { q -> q.isEmpty() || d == q || d.startsWith("$q/") }
        }
    }

    /** 被私密文件夹收走的所有媒体：两个沙箱的相册成员 + 单独放进去的项 + 私密里按路径收进来的目录 */
    fun hiddenIds(): Set<Long> {
        hiddenCache?.let { return it }
        val out = HashSet<Long>(vault.mediaIds.size + 64)
        out.addAll(vault.mediaIds)
        out.addAll(vault.decoyMediaIds)
        val vaultBuckets = HashSet<Long>()
        for (tag in bucketTags.values) {
            if (!inVaultTree(tag.folderId)) continue
            tag.key.removePrefix("bucket:").toLongOrNull()?.let { vaultBuckets.add(it) }
        }
        for (a in userAlbums) if (inVaultTree(a.folderId)) out.addAll(a.mediaIds)
        /*
         * 「从路径保存到相册列表」的目录（含子目录）也属于私密。
         *
         * 以前是「每个私密文件夹各扫一遍全库」：F 个目录 × N 条媒体，每次都要为
         * 每条媒体算一遍目录的所有写法（substring + lowercase + ArrayList），
         * 私密里放了几个大目录之后，光是重画一屏就要几百毫秒。
         * 现在先把这些目录的写法合成一个集合，再一遍扫过 items。
         */
        val vaultPaths = HashSet<String>()
        for (f in folders) {
            if (!inVaultTree(f.id)) continue
            val src = f.sourcePath.trim().trim('/')
            if (src.isEmpty()) continue
            vaultPaths.addAll(pathFormsOf(src))
        }
        val hasBuckets = vaultBuckets.isNotEmpty()
        val hasPaths = vaultPaths.isNotEmpty()
        if (hasBuckets || hasPaths) {
            for (m in items) {
                if (hasBuckets && vaultBuckets.contains(m.bucketId)) {
                    out.add(m.id)
                    continue
                }
                if (hasPaths && itemUnderPath(m, vaultPaths)) out.add(m.id)
            }
        }
        hiddenCache = out
        return out
    }

    /**
     * 私密文件夹里的全部条目 = `.nomedia` 隐藏的那批 + 真隐藏（私有库）的那批。
     *
     * 真隐藏的文件已经不在原路径了，索引里可能还留着一条指向不存在文件的旧记录
     * （搬走之前补进来的 `file://` 条目），这里按「原绝对路径」把它剔掉，
     * 否则同一张图会既以旧身份出现一次、又以真隐藏身份出现一次。
     */
    fun hiddenItems(): List<MediaItem> {
        val ids = hiddenIds()
        val realPaths = RealVault.paths(app)
        val base = ArrayList<MediaItem>(ids.size)
        for (m in items) {
            if (!ids.contains(m.id)) continue
            if (realPaths.isNotEmpty() && originKeyOf(m) in realPaths) continue
            base.add(m)
        }
        val real = RealVault.mediaItems(app)
        if (real.isEmpty()) return base
        base.addAll(real)
        base.sortByDescending { it.sortTime }
        return base
    }

    /** 「绝对目录/文件名」小写：索引和真隐藏清单比对用的同一把尺子 */
    private fun originKeyOf(m: MediaItem): String {
        val d = Nomedia.absoluteDirOf(m)?.trimEnd('/') ?: return ""
        return "$d/${m.name}".lowercase(java.util.Locale.ROOT)
    }

    /**
     * 私密文件里到底有多少项。
     *
     * 界面每重画一次都要这个数，而 [hiddenItems] 要把整个媒体库过一遍，
     * 所以缓存起来——私密关系一变（隐藏/移出/删除）由 [invalidateVaultCaches] 清掉。
     */
    fun hiddenCount(): Int {
        hiddenCountCache?.let { return it }
        val n = hiddenItems().size
        hiddenCountCache = n
        return n
    }

    /**
     * 「系统相册看不到」的条目数：这些是媒体库里没有、只能从磁盘读回来的文件。
     *
     * 它们全都躺在写了 `.nomedia` 的目录里。别的应用在那种目录里新建的文件
     * （典型就是在系统相册里编辑之后存回原路径的结果）不会进媒体库，于是
     * 系统相册里怎么找都找不到，只有 Luma 自己能看见。
     */
    fun diskOnlyCount(): Int {
        // 每重画一屏都会问这个数，以前每次都全表数一遍（几千条就是几次毫秒）
        diskOnlyCache?.let { return it }
        val n = items.count { it.uri.scheme == "file" }
        diskOnlyCache = n
        return n
    }

    /** 主界面「全部 / 照片 / 视频」看到的内容：私密内容不参与 */
    val visibleItems: List<MediaItem>
        get() {
            visibleCache?.let { return it }
            val hidden = hiddenIds()
            val realPaths = RealVault.paths(app)
            var list = if (hidden.isEmpty() && realPaths.isEmpty()) {
                items
            } else {
                items.filter {
                    !hidden.contains(it.id) && (realPaths.isEmpty() || originKeyOf(it) !in realPaths)
                }
            }
            /*
             * 「隐藏打不开的照片和视频」：在唯一的出口处统一过滤。
             *
             * 放在这里而不是各个界面里各写一遍，是因为调用方太多了——全部/照片/视频、
             * 文件夹、按目录浏览、相册封面、搜索、统计数量，全都从这里取。
             * 只要这里挡住了，任何界面都不会再蹦出一个打不开的格子。
             */
            if (BrokenMedia.enabled(app)) {
                list = list.filterNot { BrokenMedia.isHidden(app, it) }
            }
            visibleCache = list
            return list
        }

    /**
     * 「隐藏坏媒体」开关切换、或者后台验证出了新结论之后调用：
     * 把可见列表的缓存作废，并通知界面重画（关掉开关时那些项要原样回来）。
     */
    fun refreshBrokenFilter() {
        visibleCache = null
        notifyChanged()
    }

    private fun invalidateVaultCaches() {
        hiddenCache = null
        visibleCache = null
        hiddenCountCache = null
        vaultFolderIdsCache = null
        realIdCache = null
        bucketMemoVer = Long.MIN_VALUE
        bucketMemoAll = null
        bucketMemoPublic = null
    }

    fun vaultAlbums(folderId: Long): List<AlbumRef> =
        userAlbumRefs(includeVault = true).filter { it.folderId == folderId }

    fun vaultBuckets(folderId: Long): List<AlbumRef> =
        bucketAlbums(includeVault = true).filter { it.folderId == folderId }

    /**
     * 从任意一层往上找，这个文件夹属于哪个私密沙箱（真身 / 诱饵）。
     * 不在私密树里返回 0。私密子文件夹里放进去的媒体必须记在正确的沙箱里，
     * 否则诱饵里加的东西会跑到真身去。
     */
    fun vaultRootOf(folderId: Long): Long {
        if (folderId == 0L) return 0L
        var id = folderId
        var guard = 0
        while (guard++ < 64) {
            if (isVaultFolder(id)) return id
            id = folders.firstOrNull { it.id == id }?.parentId ?: 0L
            if (id == 0L) return 0L
        }
        return 0L
    }

    /**
     * 私密媒体按「所在子文件夹」分好组的 id 索引。
     *
     * 以前 [vaultMediaItems] 每调一次都要把整个媒体库扫一遍，而 `folderRefs` 会为
     * 每个子文件夹调一次——几十个文件夹就是几十遍全库。私密库几千上万条时，
     * 光是重画一屏就要几百毫秒，滑起来一卡一卡的。这里一次分好组复用。
     */
    @Volatile
    private var vaultFolderIdsCache: MutableMap<Long, Map<Long, List<Long>>>? = null

    private fun vaultIdsByFolder(root: Long): Map<Long, List<Long>> {
        val cache = vaultFolderIdsCache ?: HashMap<Long, Map<Long, List<Long>>>().also {
            vaultFolderIdsCache = it
        }
        cache[root]?.let { return it }
        val valid = folders.mapTo(HashSet<Long>(folders.size * 2)) { it.id }
        val out = HashMap<Long, MutableList<Long>>()
        for (id in vault.mediaIdsOf(root)) {
            // 旧数据没有归属记录：一律算在私密根目录
            val at = vault.mediaFolder[id] ?: root
            val effective = if (at != root && !valid.contains(at)) root else at
            out.getOrPut(effective) { ArrayList() }.add(id)
        }
        cache[root] = out
        return out
    }

    fun vaultMediaItems(folderId: Long): List<MediaItem> {
        val root = vaultRootOf(folderId)
        if (root == 0L) return emptyList()
        val ids = vaultIdsByFolder(root)[folderId] ?: emptyList()
        /*
         * 这里只铺「不属于任何相册的散项」。
         *
         * 相册里的人在相册卡里显示（见 [albumItems]），真隐藏的那批也有自己的
         * albumKey。要是这里把所有人都铺一遍，同一张图会既出现在相册卡里、
         * 又以散图身份掉到文件夹最下面——就是「相册被拆散」的观感来源。
         */
        val real = RealVault.looseItems(app, folderId)
        if (ids.isEmpty() && real.isEmpty()) return emptyList()
        val realPaths = RealVault.paths(app)
        val out = ArrayList<MediaItem>(ids.size + real.size)
        for (id in ids) {
            val m = byId[id] ?: continue
            // 已经被真隐藏搬走的旧记录剔掉，别同一张图出现两次
            if (realPaths.isNotEmpty() && originKeyOf(m) in realPaths) continue
            out.add(m)
        }
        out.addAll(real)
        out.sortByDescending { it.sortTime }
        return out
    }

    /**
     * 只要数量时不要走 [vaultMediaItems]：那条路会按 id 重建列表再排一次序，
     * 卡片上写个「N 项」不值得做这些。
     */
    fun vaultMediaCount(folderId: Long): Int {
        val root = vaultRootOf(folderId)
        if (root == 0L) return 0
        val ids = vaultIdsByFolder(root)[folderId] ?: emptyList()
        val realPaths = RealVault.paths(app)
        var n = 0
        for (id in ids) {
            val m = byId[id] ?: continue
            if (realPaths.isNotEmpty() && originKeyOf(m) in realPaths) continue
            n++
        }
        return n + RealVault.looseItems(app, folderId).size
    }

    /**
     * 私密内容所在的真实目录。
     *
     * 三个来源缺一不可：
     * 1. 已经在索引里的私密条目所在目录；
     * 2. 私密子树里「按路径绑定」的文件夹（整棵大文件夹收进来的那种）；
     * 3. 隐藏记录（[Nomedia.dirs]）——索引被清空、条目还没补回来时，只剩这份记录知道
     *    私密内容原来在哪些目录里。
     */
    fun vaultAbsoluteDirs(): Set<String> {
        val out = java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER)
        for (m in hiddenItems()) {
            Nomedia.absoluteDirOf(m)?.takeIf { it.isNotBlank() }?.let { out.add(it.trimEnd('/')) }
        }
        for (f in folders) {
            if (f.sourcePath.isBlank() || !inVaultTree(f.id)) continue
            Nomedia.absoluteOf(f.sourcePath)?.takeIf { it.isNotBlank() }?.let { out.add(it.trimEnd('/')) }
        }
        for (meta in Nomedia.dirs(app)) {
            if (meta.dir.isNotBlank()) out.add(meta.dir.trimEnd('/'))
        }
        return out
    }

    /**
     * 打开私密文件夹时把内容**一次读齐**。
     *
     * 为什么需要它：私密内容被 `.nomedia` 从系统媒体库里摘掉了，Luma 只能自己从磁盘补。
     * 以前的补法有两道坎：
     * · [Nomedia.merge] 一次最多补 6000 条，几千上万张的私密库只能补到一部分；
     * · 剩下的靠「相册/私密里记着 id」的条目回填，而系统相册是按 bucket 算成员的，
     *   根本没有逐条 id 可回填。
     * 于是每次打开只出来一部分，剩下的要靠后台刷新一轮轮往上叠——就是
     * 「等它自己一点一点慢慢增多、还一直闪」。
     *
     * 这里直接按目录递归扫盘（不经过媒体库、不设总量上限），
     * 缺什么补什么：id、bucket 身份、宽高全部沿用上一轮索引，补齐后只通知一次。
     * 在 IO 线程调用，扫几万个文件也只是几次目录遍历。
     *
     * @return 新补进来的条数
     */
    suspend fun syncVaultFromDisk(): Int = refreshLock.withLock { syncVaultLocked() }

    private suspend fun syncVaultLocked(): Int = withContext(Dispatchers.IO) {
        val dirs = vaultAbsoluteDirs()
        if (dirs.isEmpty()) return@withContext 0

        val before = HashMap<String, MediaItem>(items.size.coerceAtLeast(16) * 2)
        val known = HashSet<String>(items.size.coerceAtLeast(16) * 2)
        val usedIds = HashSet<Long>(items.size.coerceAtLeast(16) * 2)
        val bucketByDir = HashMap<String, Pair<Long, String>>()
        val liveBuckets = HashSet<Long>(items.size.coerceAtLeast(16))
        for (m in items) {
            usedIds.add(m.id)
            liveBuckets.add(m.bucketId)
            val d = Nomedia.absoluteDirOf(m)?.trimEnd('/') ?: continue
            val lower = d.lowercase(java.util.Locale.ROOT)
            val key = "$d/${m.name}".lowercase(java.util.Locale.ROOT)
            known.add(key)
            before.putIfAbsent(key, m)
            if (m.bucketId != 0L && !bucketByDir.containsKey(lower)) {
                bucketByDir[lower] = m.bucketId to m.bucketName
            }
        }
        val ledger = runCatching { IdLedger.load(app) }.getOrDefault(HashMap())
        val metaByDir = HashMap<String, Nomedia.DirMeta>()
        for (meta in Nomedia.dirs(app)) {
            metaByDir[meta.dir.trimEnd('/').lowercase(java.util.Locale.ROOT)] = meta
        }
        // 私密里已有的系统相册：目录能对上哪一张，就沿用那张卡片的身份
        val vaultTags = bucketTags.values.filter { inVaultTree(it.folderId) }
        val tagByKey = HashMap<String, BucketTag>(vaultTags.size * 2)
        for (t in vaultTags) tagByKey[t.key] = t

        val identity = HashMap<String, Pair<Long, String>>()
        fun identityOf(absDir: String, meta: Nomedia.DirMeta?): Pair<Long, String> {
            val lower = absDir.lowercase(java.util.Locale.ROOT)
            identity[lower]?.let { return it }
            val pair = bucketByDir[lower]
                ?: run {
                    // 目录 → 可能对应的 bucketId（全路径哈希优先，其次名字），命中的那张卡片就算它的
                    var hit: BucketTag? = null
                    for (cid in AlbumRepair.candidateIds(absDir)) {
                        val t = tagByKey["bucket:$cid"] ?: continue
                        hit = t
                        break
                    }
                    if (hit != null) {
                        val bid = hit.key.removePrefix("bucket:").toLongOrNull() ?: 0L
                        val nm = hit.alias.ifBlank { hit.lastKnownName }
                            .ifBlank { java.io.File(absDir).name }
                        bid to nm
                    } else {
                        val fromMeta = meta?.bucketId ?: 0L
                        if (fromMeta != 0L) {
                            val nm = meta?.bucketName.orEmpty()
                            fromMeta to (nm.ifBlank { java.io.File(absDir).name })
                        } else {
                            // 和 Nomedia.merge 用同一种算法，保证同目录算出同一个 bucket
                            lower.hashCode().toLong() to java.io.File(absDir).name
                        }
                    }
                }
            identity[lower] = pair
            return pair
        }

        val extra = ArrayList<MediaItem>()
        val walked = HashSet<String>()
        // 这一轮补回来的条目落在哪些 bucket：用来判断「哪些私密相册仍然是空的」
        val touchedBuckets = HashSet<Long>()

        /** 把一个文件收进索引；id、相册身份尽量沿用上一轮 */
        fun ingest(
            f: java.io.File,
            abs: String,
            meta: Nomedia.DirMeta?,
            top: Boolean,
            forced: Pair<Long, String>?
        ) {
            if (f.name.startsWith(".")) return
            val lowerName = f.name.lowercase(java.util.Locale.ROOT)
            val dot = lowerName.lastIndexOf('.')
            if (dot <= 0) return
            val ext = lowerName.substring(dot + 1)
            val isVideo = ext in VIDEO_EXT
            if (!isVideo && ext !in IMAGE_EXT) return
            val key = "$abs/${f.name}".lowercase(java.util.Locale.ROOT)
            if (!known.add(key)) return
            val old = before[key]
            val (bucketId, bucketName) = forced ?: identityOf(abs, meta)
            // —— id：能沿用就沿用，相册归属和私密关系都认这个号 ——
            val recordedId = when {
                old != null && old.id != 0L && !usedIds.contains(old.id) -> old.id
                top -> meta?.ids?.get(f.name)?.takeIf { it != 0L && !usedIds.contains(it) }
                else -> null
            }
            val ledgerKey = (Nomedia.relDirOf(abs).trimEnd('/') + "/" + f.name)
                .lowercase(java.util.Locale.ROOT)
            val ledgerId = ledger[ledgerKey]?.takeIf { it != 0L && !usedIds.contains(it) }
            val id = recordedId ?: ledgerId ?: Nomedia.stableId(f.absolutePath)
            usedIds.add(id)
            touchedBuckets.add(bucketId)
            extra.add(
                MediaItem(
                    id = id,
                    uri = Uri.fromFile(f),
                    isVideo = isVideo,
                    bucketId = bucketId,
                    bucketName = bucketName,
                    name = f.name,
                    dateTaken = old?.dateTaken ?: 0L,
                    dateAdded = old?.dateAdded ?: f.lastModified(),
                    dateModified = f.lastModified(),
                    size = f.length(),
                    width = old?.width ?: 0,
                    height = old?.height ?: 0,
                    duration = old?.duration ?: 0L,
                    mime = old?.mime ?: DiskIndex.mimeOf(f),
                    path = Nomedia.relDirOf(abs)
                )
            )
        }

        fun walk(
            dir: java.io.File,
            meta: Nomedia.DirMeta?,
            top: Boolean,
            depth: Int,
            forced: Pair<Long, String>? = null,
            deep: Boolean = true
        ) {
            if (depth > 16 || extra.size >= VAULT_SYNC_LIMIT) return
            val abs = dir.absolutePath.trimEnd('/')
            val lower = abs.lowercase(java.util.Locale.ROOT)
            if (!walked.add(lower)) return
            val files = runCatching { dir.listFiles() }.getOrNull() ?: return
            for (f in files) {
                if (extra.size >= VAULT_SYNC_LIMIT) return
                if (f.isDirectory) {
                    if (deep && !f.name.startsWith(".")) {
                        walk(f, meta, false, depth + 1, forced, deep = true)
                    }
                    continue
                }
                ingest(f, abs, meta, top, forced)
            }
        }

        // ① 按「隐藏记录 / 私密里按路径绑定的目录」递归扫盘
        for (d in dirs) {
            val f = java.io.File(d)
            if (!f.isDirectory) continue
            walk(
                f,
                metaByDir[d.trimEnd('/').lowercase(java.util.Locale.ROOT)],
                true,
                0
            )
        }

        /*
         * ② 还有整张空着的私密相册时，按磁盘反查目录。
         *
         * 为什么需要：`nomedia.json` 在几个版本里被清过，目录记录一丢，① 就不知道
         * 该去哪个目录找；而私密相册卡片是按 bucket 记的，只要媒体库把那些行摘掉，
         * 卡片就永远是 0 项——用户看到的就是「一打开只有一部分，等它慢慢变多」。
         * 这里拿「一张都没有的私密相册」当线索，用和修复功能同一套候选写法反查目录，
         * 找到就把那一层的文件整批装回去。只认私密里的相册，不会动公共内容。
         */
        val stillEmpty = vaultTags.mapNotNull { t ->
            val bid = t.key.removePrefix("bucket:").toLongOrNull() ?: return@mapNotNull null
            if (liveBuckets.contains(bid) || touchedBuckets.contains(bid)) null else bid
        }
        if (stillEmpty.isNotEmpty() && extra.size < VAULT_SYNC_LIMIT) {
            val scan = diskScanCached()
            val byPath = scan.byPath.filterValues { it.isNotEmpty() }
            val perDir = byPath.keys.map { it to AlbumRepair.candidateIds(it) }
            val kinds = perDir.firstOrNull()?.second?.size ?: 0
            var bestHits = 0
            var bestMap: Map<Long, String>? = null
            for (k in 0 until kinds) {
                val map = HashMap<Long, String>(perDir.size * 2)
                for ((dir, ids) in perDir) map.putIfAbsent(ids[k], dir)
                var hits = 0
                for (id in stillEmpty) if (map.containsKey(id)) hits++
                if (hits > bestHits) {
                    bestHits = hits
                    bestMap = map
                }
            }
            val map = bestMap
            if (map != null) {
                for (bid in stillEmpty) {
                    val dirPath = map[bid] ?: continue
                    val tag = tagByKey["bucket:$bid"] ?: continue
                    val name = tag.alias.ifBlank { tag.lastKnownName }
                        .ifBlank { java.io.File(dirPath).name }
                    val dir = java.io.File(dirPath)
                    if (!dir.isDirectory) continue
                    // 一个 bucket 就是那一个目录，只收这一层，别把子目录算进来
                    walk(dir, metaByDir[dirPath.lowercase(java.util.Locale.ROOT)], true, 0,
                        forced = bid to name, deep = false)
                }
            }
        }

        if (extra.isNotEmpty()) {
            // 只把新补的那批排一次，再和已有列表线性合并：
            // 几千上万条时，整表 sortedByDescending 是每次进私密都要付一次的几百毫秒
            items = dropRealHidden(dedupeByIdentity(mergeSorted(items, extra.sortedByDescending { it.sortTime })))
            rebuildIndex()
            runCatching { IdLedger.sync(app, items) }
            persistIndexIfChanged(items, lastLibrarySig)
            invalidateVaultCaches()
            withContext(Dispatchers.Main) { notifyChanged() }
        }
        extra.size
    }

    @Volatile
    private var diskScanCache: DiskIndex.Scan? = null
    @Volatile
    private var diskScanAt = 0L

    /**
     * 整盘目录清单，短时间复用。
     *
     * 只用来给「空着的私密相册」反查目录：一次遍历几万个文件，连续进出私密时
     * 没必要每回都重扫一遍。文件系统真变了，下一次刷新会重建索引，这里过期也无妨。
     */
    private fun diskScanCached(): DiskIndex.Scan {
        val cached = diskScanCache
        if (cached != null && System.currentTimeMillis() - diskScanAt < DISK_SCAN_TTL_MS) {
            return cached
        }
        val scan = runCatching { DiskIndex.scan() }.getOrDefault(
            DiskIndex.Scan(emptyMap(), emptyMap(), emptySet(), 0)
        )
        diskScanCache = scan
        diskScanAt = System.currentTimeMillis()
        return scan
    }

    /**
     * 把媒体放进私密。`folderId` 是当前所在的容器（可能是私密里的子文件夹）；
     * `into` 留空就放在这一层。归属会一起落盘，子文件夹里加的东西不会全跑到根目录。
     */
    fun addMediaToVault(folderId: Long, ids: Collection<Long>, into: Long = folderId) {
        if (ids.isEmpty()) return
        val root = vaultRootOf(folderId)
        if (root == 0L) return
        vault.mediaIdsOf(root).addAll(ids)
        val target = if (into == 0L) root else into
        for (id in ids) vault.mediaFolder[id] = target
        VaultStore.save(app, vault)
        invalidateVaultCaches()
        notifyChanged()
    }

    /** 这项是「单独放进私密」的，还是整个目录/相册被收进来的 */
    fun isIndividuallyInVault(id: Long): Boolean =
        vault.mediaIds.contains(id) || vault.decoyMediaIds.contains(id)

    fun removeMediaFromVault(folderId: Long, ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val root = vaultRootOf(folderId)
        val set = vault.mediaIdsOf(if (root == 0L) folderId else root)
        set.removeAll(ids.toHashSet())
        for (id in ids) vault.mediaFolder.remove(id)
        VaultStore.save(app, vault)
        invalidateVaultCaches()
        notifyChanged()
    }

    /**
     * 文件夹离开私密时，把「挂在这个子树里」的单独媒体一并放出来。
     * 不这么做的话，它们已经不在私密里了，却仍然被 mediaIds 挡在公共列表之外，
     * 变成哪边都看不见的孤儿。
     */
    private fun releaseVaultMediaUnder(folderId: Long) {
        val doomed = HashSet<Long>()
        fun collect(fid: Long, depth: Int) {
            if (depth > 64 || !doomed.add(fid)) return
            for (f in folders) if (f.parentId == fid && !isVaultFolder(f.id)) collect(f.id, depth + 1)
        }
        collect(folderId, 0)
        val ids = vault.mediaFolder.filterValues { doomed.contains(it) }.keys.toList()
        if (ids.isEmpty()) return
        for (id in ids) {
            vault.mediaFolder.remove(id)
            vault.mediaIds.remove(id)
            vault.decoyMediaIds.remove(id)
        }
        VaultStore.save(app, vault)
    }

    /** 设置真身密码；顺带清掉指纹（改了密码就该重新确认一次） */
    fun setVaultPin(pin: String) {
        vault.salt = VaultStore.newSalt()
        vault.hash = VaultStore.pinHash(pin, vault.salt)
        VaultStore.save(app, vault)
        invalidateVaultCaches()
        notifyChanged()
    }

    /** 设置 / 清除诱饵密码，传空串表示关闭诱饵 */
    fun setDecoyPin(pin: String) {
        if (pin.isBlank()) {
            // 关掉诱饵时，诱饵里的内容不能就这么「人间蒸发」：
            // 媒体并回真身，文件夹和相册改挂到真身根目录，进私密文件夹还能看到，
            // 不会变成谁也打不开的孤儿 id / 孤儿文件夹。
            if (vault.decoyMediaIds.isNotEmpty()) {
                vault.mediaIds.addAll(vault.decoyMediaIds)
                vault.decoyMediaIds.clear()
            }
            for (f in folders) {
                if (f.parentId == VAULT_DECOY_FOLDER_ID) f.parentId = VAULT_FOLDER_ID
            }
            for (a in userAlbums) {
                if (a.folderId == VAULT_DECOY_FOLDER_ID) a.folderId = VAULT_FOLDER_ID
            }
            for (t in bucketTags.values) {
                if (t.folderId == VAULT_DECOY_FOLDER_ID) t.folderId = VAULT_FOLDER_ID
            }
            // 归属记录里的「诱饵根」也一起改到真身根
            for ((mid, fid) in vault.mediaFolder.entries.toList()) {
                if (fid == VAULT_DECOY_FOLDER_ID) vault.mediaFolder[mid] = VAULT_FOLDER_ID
                else if (fid != VAULT_FOLDER_ID && !inVaultTree(fid)) vault.mediaFolder[mid] = VAULT_FOLDER_ID
            }
            vault.decoySalt = ""
            vault.decoyHash = ""
            persistAlbums()
        } else {
            vault.decoySalt = VaultStore.newSalt()
            vault.decoyHash = VaultStore.pinHash(pin, vault.decoySalt)
        }
        VaultStore.save(app, vault)
        invalidateVaultCaches()
        notifyChanged()
    }

    /**
     * 从磁盘重新读一遍私密状态。
     *
     * 密码页、设置页都可能改过 vault.json，回到前台时对一次账，
     * 免得内存里还是旧值（比如刚设完诱饵密码却仍显示「未设置」）。
     */
    fun reloadVault() {
        val disk = VaultStore.load(app)
        if (disk.hash == vault.hash && disk.decoyHash == vault.decoyHash &&
            disk.biometric == vault.biometric &&
            disk.mediaIds == vault.mediaIds && disk.decoyMediaIds == vault.decoyMediaIds
        ) return
        vault.salt = disk.salt
        vault.hash = disk.hash
        vault.decoySalt = disk.decoySalt
        vault.decoyHash = disk.decoyHash
        vault.biometric = disk.biometric
        vault.mediaIds.clear()
        vault.mediaIds.addAll(disk.mediaIds)
        vault.decoyMediaIds.clear()
        vault.decoyMediaIds.addAll(disk.decoyMediaIds)
        vault.mediaFolder.clear()
        vault.mediaFolder.putAll(disk.mediaFolder)
        invalidateVaultCaches()
        notifyChanged()
    }

    /** 密码校验：真身 / 诱饵 / 不对 */
    fun checkVaultPin(pin: String): VaultUnlock {
        if (!vault.configured) return VaultUnlock.NONE
        if (vault.pinMatches(pin, vault.salt, vault.hash)) return VaultUnlock.REAL
        if (vault.decoyConfigured && vault.pinMatches(pin, vault.decoySalt, vault.decoyHash)) {
            return VaultUnlock.DECOY
        }
        return VaultUnlock.NONE
    }

    fun isDecoyPin(pin: String): Boolean =
        vault.decoyConfigured && vault.pinMatches(pin, vault.decoySalt, vault.decoyHash)

    fun setVaultBiometric(on: Boolean) {
        vault.biometric = on
        VaultStore.save(app, vault)
    }

    /**
     * 系统相册列表。
     *
     * bucket 的成员永远实时从媒体库算（新拍的照片会自动进来），
     * 这里只负责叠加应用内的「所属文件夹」和「显示名」。
     */
    fun bucketAlbums(includeVault: Boolean = false): List<AlbumRef> {
        /*
         * 同一帧里这个函数会被调好几次（相册列表、文件夹卡片、子文件夹统计各一次），
         * 每次都要把整个媒体库按 bucket 分一遍桶。按数据版本缓存一份，
         * 版本没变就直接复用——重画一屏从「扫三遍全库」变成「扫一遍」。
         */
        if (bucketMemoVer == dataVersion) {
            (if (includeVault) bucketMemoAll else bucketMemoPublic)?.let { return it }
        }
        val map = LinkedHashMap<Long, MutableList<MediaItem>>()
        val dropBrokenItems = BrokenMedia.enabled(app)
        // 公共列表里不能出现私密内容的相册：目录被 .nomedia 藏起来之后，系统相册的
        // 归属记录有可能还没跟上（或补回来的条目算出了新的 bucket），光靠
        // 「记录里的 folderId」过滤会漏。直接从条目层挡住更稳。
        val hidden = if (includeVault) emptySet<Long>() else hiddenIds()
        for (m in items) {
            if (!includeVault && hidden.contains(m.id)) continue
            // 打不开的条目不参与建相册：否则相册卡片上的「N 项」和点进去看到的数量对不上
            if (dropBrokenItems && BrokenMedia.isHidden(app, m)) continue
            map.getOrPut(m.bucketId) { mutableListOf() }.add(m)
        }
        // 顺手记住每个系统相册最后一次的真实名字，供「目录暂时不可用」时顶上
        var nameDirty = false
        for ((bid, list) in map) {
            val tag = bucketTags["bucket:$bid"] ?: continue
            val real = list[0].bucketName
            if (real.isNotBlank() && tag.lastKnownName != real) {
                tag.lastKnownName = real
                nameDirty = true
            }
        }
        if (nameDirty) {
            runCatching { LumaStore.saveBucketTags(app, bucketTags.values.toList()) }
        }

        val out = ArrayList<AlbumRef>(map.size + 4)
        for ((bid, list) in map) {
            val key = "bucket:$bid"
            val tag = bucketTags[key]
            val alias = tag?.alias?.takeIf { it.isNotBlank() }
            val custom = tag?.coverId?.takeIf { it != 0L }?.let { byId[it] }
            // 名字优先级：用户改过的别名 > 系统给的真实目录名 > 记录里最后一次见到的名字 > 未命名
            // （「相册」是早期从磁盘补条目时的占位名，不能当真名用）
            val real = list[0].bucketName.trim().let { if (it == "相册") "" else it }
            val known = tag?.lastKnownName?.trim().orEmpty()
            // 额外加进来的那些（不在这个目录里的）也要算进总数
            val extraCount = tag?.extraIds?.count { id -> byId[id]?.bucketId != bid } ?: 0
            /*
             * 真隐藏在私有库里的成员也要算。
             *
             * 文件搬走之后就不在 `map` 里了，只数 list 会让一个被真隐藏的相册
             * 显示成「0 项」，即使点进去还能看到人。数量口径必须和 albumItems 一致。
             */
            val realMembers = RealVault.itemsOfAlbum(app, key)
            out.add(
                AlbumRef(
                    key = key,
                    name = alias ?: real.takeIf { it.isNotBlank() }
                    ?: known.takeIf { it.isNotBlank() }
                    ?: "未命名",
                    count = list.size + extraCount + realMembers.size,
                    cover = coverOf(custom) ?: pickCover(list) ?: pickCover(realMembers),
                    isUser = false,
                    userAlbumId = 0,
                    folderId = tag?.folderId ?: 0L
                )
            )
        }

        /**
         * 已经「归档」（放进文件夹 / 改过名 / 设过封面 / 放进私密）的系统相册，
         * 即使此刻一张照片都看不到，也必须留在列表里。
         *
         * 以前这里是纯粹「从当前媒体反推 bucket」，目录一旦暂时读不到
         * （被 .nomedia 摘掉条目、扫描还没跑完），整个相册就直接从界面上消失了，
         * 用户看到的就是「文件夹少了」。
         */
        for (tag in bucketTags.values) {
            if (!tag.key.startsWith("bucket:")) continue
            val bid = tag.key.removePrefix("bucket:").toLongOrNull() ?: continue
            if (map.containsKey(bid)) continue
            // 只有额外成员、目录里一张都没有的相册（用户往空相册里加过东西），也得留着
            val extraOnly = tag.extraIds.count { id -> byId[id]?.bucketId != bid }
            val realMembers = RealVault.itemsOfAlbum(app, tag.key)
            // 全部成员都被真隐藏时，map 里根本没有这个 bucketId，这里就是它唯一的出路
            if (tag.folderId == 0L && tag.alias.isBlank() && tag.coverId == 0L &&
                extraOnly == 0 && realMembers.isEmpty()
            ) continue
            val alias = tag.alias.takeIf { it.isNotBlank() }
            out.add(
                AlbumRef(
                    key = tag.key,
                    name = alias ?: tag.lastKnownName.ifBlank { "未命名" },
                    count = extraOnly + realMembers.size,
                    cover = coverOf(if (tag.coverId != 0L) byId[tag.coverId] else null)
                        ?: pickCover(tag.extraIds.mapNotNull { byId[it] })
                        ?: pickCover(realMembers),
                    isUser = false,
                    userAlbumId = 0,
                    folderId = tag.folderId
                )
            )
        }

        val built = out.filter { includeVault || !inVaultTree(it.folderId) }
            // 「未命名且 0 项」的系统相册没有任何信息量：多半是目录暂时读不到时留下的
            // 空壳记录，点进去也只是一片空白。放它在列表里只会让人以为整理坏了。
            .filterNot { it.name == "未命名" && it.count == 0 }
            .sortedWith(compareByDescending<AlbumRef> { it.count })
        if (bucketMemoVer != dataVersion) {
            bucketMemoVer = dataVersion
            bucketMemoAll = null
            bucketMemoPublic = null
        }
        if (includeVault) bucketMemoAll = built else bucketMemoPublic = built
        return built
    }

    private var bucketMemoVer = Long.MIN_VALUE
    private var bucketMemoAll: List<AlbumRef>? = null
    private var bucketMemoPublic: List<AlbumRef>? = null

    /** 指定文件夹里的系统相册 */
    fun bucketRefsIn(folderId: Long): List<AlbumRef> =
        bucketAlbums(includeVault = inVaultTree(folderId)).filter { it.folderId == folderId }

    /** 同上，只要数量：不额外复制一份列表 */
    fun bucketRefsInCount(folderId: Long): Int =
        bucketAlbums(includeVault = inVaultTree(folderId)).count { it.folderId == folderId }

    fun bucketRefsCount(folderId: Long): Int = bucketTags.values.count { it.folderId == folderId }

    fun albumItems(key: String): List<MediaItem> {
        if (isVaultMediaKey(key)) {
            return vaultMediaItems(if (key == VAULT_DECOY_MEDIA_KEY) VAULT_DECOY_FOLDER_ID else VAULT_FOLDER_ID)
        }
        /*
         * 真隐藏在私有库里的成员。
         *
         * 这部分以前完全没考虑：文件被搬走之后不在 `items` 里，于是
         * 系统相册靠 bucketId 推成员 → 一个都不剩；自建相册靠 mediaIds 查
         * → 一个都查不到。相册卡就成了一副「只有名字」的空壳，内容全
         * 掉到文件夹底部。现在按清单里记的 albumKey 把人接回来。
         */
        val realMembers = RealVault.itemsOfAlbum(app, key)
        return if (key.startsWith("bucket:")) {
            val bid = key.removePrefix("bucket:").toLongOrNull() ?: return realMembers
            val extra = bucketTags[key]?.extraIds
            val base = if (extra.isNullOrEmpty()) {
                items.filter { it.bucketId == bid }
            } else {
                // 目录里的 + 用户后来「加进来」的，合起来才是这个相册现在的内容
                items.filter { it.bucketId == bid || extra.contains(it.id) }
            }
            val albumFolder = bucketTags[key]?.folderId ?: 0L
            val merged = if (inVaultTree(albumFolder)) {
                base
            } else {
                // 一次取好：以前在 filter 的 lambda 里逐条调 hiddenIds()，
                // 虽然内部有缓存，但几千次函数调用 + 集合判断仍然白费
                val hidden = hiddenIds()
                dropBroken(base.filterNot { hidden.contains(it.id) })
            }
            if (realMembers.isEmpty()) merged else merged + realMembers
        } else {
            val id = key.removePrefix("user:").toLongOrNull() ?: return realMembers
            val album = userAlbums.firstOrNull { it.id == id } ?: return realMembers
            /*
             * 这里以前是 `items.filter { album.mediaIds.contains(it.id) }`。
             * mediaIds 是 List，contains 是线性扫描 —— 全库条数 × 相册成员数，
             * 一个几千张的相册打开一次就是几百万次比较，全在主线程上。
             * 换成 HashSet 之后是 O(n + m)。
             */
            val ids = album.mediaIds.toHashSet()
            val base = items.filter { ids.contains(it.id) }
            // 普通相册里如果混进了私密内容，也要过滤掉，避免从这里看到。
            // 注意这里必须用「整棵子树」判断：相册挂在私密里的某个子文件夹上时，
            // 只比直接父级会把它当成普通相册，成员被 hiddenIds 全部滤掉——
            // 表现就是「私密子文件夹里的自建相册点进去是空的」。
            val inVaultAlbum = inVaultTree(album.folderId)
            val merged = if (inVaultAlbum) {
                base
            } else {
                val hidden = hiddenIds()
                dropBroken(base.filterNot { hidden.contains(it.id) })
            }
            if (realMembers.isEmpty()) merged else merged + realMembers
        }
    }

    /**
     * 「隐藏打不开的照片和视频」打开时，把被藏掉的条目从列表里摘出去。
     *
     * `visibleItems` 已经统一挡过一道，但相册和文件夹是从 `items` 里按 id 取的
     * （为了「引用不丢」），所以这两个出口要单独过一遍，否则点进相册又能看到它们。
     */
    private fun dropBroken(list: List<MediaItem>): List<MediaItem> =
        if (!BrokenMedia.enabled(app)) list
        else list.filterNot { BrokenMedia.isHidden(app, it) }

    // ---------------- 系统相册的额外成员 ----------------

    /**
     * 把一张图「加进」某个系统相册，或从里面拿掉。
     *
     * 只动引用，不动文件：系统相册里本来就有的那些（谁的目录在里面谁就属于它）
     * 是删不掉的——要移出去得去文件管理器里搬文件，这一点在界面上会说明。
     */
    fun toggleBucketMedia(key: String, mediaId: Long, on: Boolean): Boolean {
        if (!key.startsWith("bucket:")) return false
        val tag = bucketTags.getOrPut(key) { BucketTag(key) }
        val changed = if (on) tag.extraIds.add(mediaId) else tag.extraIds.remove(mediaId)
        // persistAlbums() 末尾已经 notifyChanged()，这里不用再通知一次
        if (changed) persistAlbums()
        return changed
    }

    /** 这张图是不是「本来就」住在这个系统相册对应的目录里（这种删不掉，只能搬文件） */
    fun livesInBucket(key: String, mediaId: Long): Boolean {
        if (!key.startsWith("bucket:")) return false
        val bid = key.removePrefix("bucket:").toLongOrNull() ?: return false
        return byId[mediaId]?.bucketId == bid
    }

    fun inBucket(key: String, mediaId: Long): Boolean =
        livesInBucket(key, mediaId) || bucketTags[key]?.extraIds?.contains(mediaId) == true


    /**
     * 从一串候选里挑一张能用的封面。
     *
     * 「隐藏打不开的照片和视频」打开之后，被藏起来的条目不能再当封面，
     * 否则相册/文件夹上就顶着一块黑灰（缩略图也解不出来）。这里逐张往后找，
     * 找到第一张能正常显示的；一张都不剩时返回 null——界面会退回文件夹图标，
     * 比一块黑图干净。
     */
    fun pickCover(list: Iterable<MediaItem>): MediaItem? {
        for (m in list) if (!BrokenMedia.isHidden(app, m)) return m
        return null
    }

    /** 单张封面候选也要过一遍同样的判断（用户手动指定的封面可能是坏图） */
    fun coverOf(m: MediaItem?): MediaItem? = m?.takeIf { !BrokenMedia.isHidden(app, it) }

    fun userAlbumRefs(includeVault: Boolean = false): List<AlbumRef> {
        // 开关只读一次：以前每个成员都要调一次 isHidden()，而它内部要先读一次开关。
        // 相册多、成员多的时候，光是这层判断就是几千次函数调用。
        val checkBroken = BrokenMedia.enabled(app)
        return userAlbums.map { a ->
            val fixed = if (a.coverId != 0L) {
                byId[a.coverId]?.takeIf { !checkBroken || !BrokenMedia.isHidden(app, it) }
            } else null
            // 数量与「第一张能当封面的图」一趟算完，不再为封面单独建一个列表
            var count = 0
            var first: MediaItem? = null
            for (id in a.mediaIds) {
                val m = byId[id] ?: continue
                if (checkBroken && BrokenMedia.isHidden(app, m)) continue
                count++
                if (first == null) first = m
            }
            // 真隐藏在私有库里的成员：文件搬走后 mediaIds 里那些 id 已经查不到了，
            // 不补上这一步，自建相册被真隐藏后就会显示成 0 项的空壳
            val realMembers = RealVault.itemsOfAlbum(app, "user:${a.id}")
            AlbumRef(
                key = "user:${a.id}",
                name = a.name,
                // 数量按「现在真的能看到几张」算。引用本身一条都不删，
                // 所以即使某些文件暂时不在（隐藏中 / 扫描没跑完），相册也不会凭空消失
                count = count + realMembers.size,
                cover = fixed ?: first ?: realMembers.firstOrNull(),
                isUser = true,
                userAlbumId = a.id,
                folderId = a.folderId
            )
        }.filter { includeVault || !inVaultTree(it.folderId) }
    }

    // ---------------- 文件夹 ----------------

    fun folder(id: Long): AlbumFolder? =
        if (id == VAULT_FOLDER_ID) vaultFolderStub
        else if (id == VAULT_DECOY_FOLDER_ID) decoyFolderStub
        else folders.firstOrNull { it.id == id }

    fun foldersIn(parentId: Long): List<AlbumFolder> =
        folders.filter { it.parentId == parentId }.sortedBy { it.createdAt }

    fun albumsIn(folderId: Long): List<UserAlbum> =
        userAlbums.filter { it.folderId == folderId }.sortedBy { it.createdAt }

    /**
     * 只要数量时用这两个：界面上「N 个相册 / N 个子文件夹」以前是
     * `albumsIn(x).size`，为了一个数字先建列表、再排序，纯浪费。
     */
    fun albumCountIn(folderId: Long): Int = userAlbums.count { it.folderId == folderId }

    fun folderCountIn(parentId: Long): Int = folders.count { it.parentId == parentId }

    /**
     * 一个文件夹（含子文件夹、含按真实路径绑定的目录）里的全部媒体。
     *
     * 这是「进入文件夹后点全部 / 照片 / 视频，只在这个文件夹里筛」的数据来源。
     * 以前这三个 tab 永远查全局列表，于是点一下就把用户甩回主界面，
     * 看着像「从文件夹里被踢出去了」。
     */
    fun folderMedia(folderId: Long, deep: Boolean = true): List<MediaItem> {
        if (folderId == 0L) return visibleItems
        if (isVaultFolder(folderId)) return vaultMediaItems(folderId)
        // 私密文件夹里的子文件夹：取内容的池子要用「全部条目」，
        // 因为它的内容恰恰是 visibleItems 已经剔掉的那些
        val vaultSide = inVaultTree(folderId)
        val pool = if (vaultSide) items else visibleItems
        val out = LinkedHashMap<Long, MediaItem>()
        /*
         * 先把「相册 / 系统相册 → 内容」的索引建好。
         *
         * 以前这两样都是在 collect() 里现查：albumsIn(id) 每次都把全部自建相册
         * filter + sort 一遍，系统相册则更糟——每个子文件夹都要拿 bucketId 集合
         * 把整个媒体库扫一遍（N 个文件夹 × M 条媒体）。目录层级一深，进一次文件夹
         * 就是几十遍全库扫描。现在整棵树只扫一次。
         */
        val albumsByFolder = userAlbums.groupBy { it.folderId }
        val bucketIdsByFolder = HashMap<Long, MutableList<Long>>()
        for (r in bucketAlbums(includeVault = vaultSide)) {
            val bid = r.key.removePrefix("bucket:").toLongOrNull() ?: continue
            bucketIdsByFolder.getOrPut(r.folderId) { ArrayList(2) }.add(bid)
        }
        val mediaByBucket = HashMap<Long, MutableList<MediaItem>>()
        for (m in pool) mediaByBucket.getOrPut(m.bucketId) { ArrayList() }.add(m)

        fun collect(id: Long, guard: Int) {
            if (guard > 24) return
            // 单独放进私密这个文件夹的照片视频（不挂在任何相册里）
            if (vaultSide) for (m in vaultMediaItems(id)) out[m.id] = m
            // 自建相册：按引用取
            for (a in albumsByFolder[id].orEmpty()) {
                for (mid in a.mediaIds) byId[mid]?.let { out[it.id] = it }
                // 真隐藏在私有库里的成员不在索引里，得直接从清单补
                if (vaultSide) {
                    for (m in RealVault.itemsOfAlbum(app, "user:${a.id}")) out[m.id] = m
                }
            }
            // 系统相册：按 bucket 归到这里的（查倒排表，不再扫全库）
            for (bid in bucketIdsByFolder[id].orEmpty()) {
                mediaByBucket[bid]?.let { list -> for (m in list) out[m.id] = m }
                if (vaultSide) {
                    for (m in RealVault.itemsOfAlbum(app, "bucket:$bid")) out[m.id] = m
                }
            }
            // 绑定真实目录的文件夹：目录里的文件
            folder(id)?.sourcePath?.takeIf { it.isNotBlank() }?.let { p ->
                val forms = pathFormsOf(p)
                if (vaultSide) {
                    for (m in pool) if (itemUnderPath(m, forms)) out[m.id] = m
                } else {
                    for (m in mediaInPath(p, deep = true)) out[m.id] = m
                }
            }
            if (deep) for (f in foldersIn(id)) collect(f.id, guard + 1)
        }
        collect(folderId, 0)
        return if (vaultSide) out.values.toList() else dropBroken(out.values.toList())
    }

    fun folderRefs(parentId: Long): List<FolderRef> {
        val vaultSide = inVaultTree(parentId)
        val pool = if (vaultSide) items else visibleItems
        // bucketAlbums() 要遍历全部媒体，这里先算一次给所有子文件夹复用。
        // 私密里的子文件夹也要能数到自己的系统相册，所以按是否在私密里放开过滤。
        val buckets = bucketAlbums(includeVault = vaultSide)
        val bucketIdsByFolder = HashMap<Long, MutableSet<Long>>()
        // 按文件夹分好组：下面每个子文件夹都要用一次，以前是每个文件夹扫一遍全部相册（F×B）
        val bucketsByFolder = HashMap<Long, MutableList<AlbumRef>>()
        for (r in buckets) {
            bucketsByFolder.getOrPut(r.folderId) { ArrayList(2) }.add(r)
            val bid = r.key.removePrefix("bucket:").toLongOrNull() ?: continue
            bucketIdsByFolder.getOrPut(r.folderId) { HashSet() }.add(bid)
        }
        // bucketId → 媒体 id 先倒排一次：否则每个子文件夹都要把整个库扫一遍
        val idsByBucket = HashMap<Long, MutableList<Long>>()
        for (m in pool) idsByBucket.getOrPut(m.bucketId) { ArrayList() }.add(m.id)
        val childrenOf = folders.groupBy { it.parentId }

        /*
         * 卡片上的「N 项」必须等于点进去看到的条数。
         *
         * 以前这里只数「直接挂在当前文件夹下的相册与系统相册」，完全不看子文件夹；
         * 而点进去走的 folderMedia() 是递归整棵子树的。于是内容只要在下一层，
         * 卡片就永远写着 0 项、顶一个灰文件夹图标，点开却满满一屏。
         * 这不是缓存没跟上——两套算法本身对不上，刷新多少次都不会变。
         *
         * 现在改成同一套口径：直接内容 ∪ 各子文件夹内容，按媒体 id 去重（和
         * folderMedia 的 LinkedHashMap 去重等价）。memo 保证每个文件夹只算一次，
         * 不会因为层级深就指数级重复。
         */
        val memo = HashMap<Long, MutableSet<Long>>()
        fun idsUnder(id: Long, depth: Int): MutableSet<Long> {
            memo[id]?.let { return it }
            val acc = HashSet<Long>()
            if (depth > 24) return acc
            memo[id] = acc                      // 先登记：父子成环时直接复用，不会无限递归
            // 单独放进私密这个文件夹的照片视频
            if (vaultSide) for (m in vaultMediaItems(id)) acc.add(m.id)
            // 自建相册：按引用取
            for (a in albumsIn(id)) {
                for (mid in a.mediaIds) if (byId.containsKey(mid)) acc.add(mid)
                // 真隐藏的成员不在索引里，按 albumKey 补进来，否则卡片会写 0 项
                if (vaultSide) for (m in RealVault.itemsOfAlbum(app, "user:${a.id}")) acc.add(m.id)
            }
            // 系统相册：按 bucket 归到这里的
            bucketIdsByFolder[id]?.let { bids ->
                for (bid in bids) {
                    idsByBucket[bid]?.let { acc.addAll(it) }
                    if (vaultSide) for (m in RealVault.itemsOfAlbum(app, "bucket:$bid")) acc.add(m.id)
                }
            }
            // 绑定真实目录的文件夹：目录里的文件（含子目录）
            folder(id)?.sourcePath?.takeIf { it.isNotBlank() }?.let { p ->
                if (vaultSide) {
                    val forms = pathFormsOf(p)
                    for (m in pool) if (itemUnderPath(m, forms)) acc.add(m.id)
                } else {
                    for (m in mediaInPath(p, deep = true)) acc.add(m.id)
                }
            }
            for (c in childrenOf[id].orEmpty()) acc.addAll(idsUnder(c.id, depth + 1))
            return acc
        }

        return foldersIn(parentId).map { f ->
            val albums = albumsIn(f.id)
            val innerBuckets = bucketsByFolder[f.id].orEmpty()
            val ids = idsUnder(f.id, 0)
            // 数数量和挑封面跑同一趟：优先取非视频里最新的一张，
            // 没有非视频就用最新的一条，保证「有内容就一定有封面」
            var visible = 0
            var bestImage: MediaItem? = null
            var bestAny: MediaItem? = null
            val realMap = if (vaultSide) realById() else null
            for (id in ids) {
                val m = byId[id] ?: realMap?.get(id) ?: continue
                if (BrokenMedia.isHidden(app, m)) continue
                visible++
                if (bestAny == null || m.sortTime > bestAny.sortTime) bestAny = m
                if (!m.isVideo && (bestImage == null || m.sortTime > bestImage.sortTime)) bestImage = m
            }
            FolderRef(
                id = f.id,
                name = f.name,
                // 「N 个相册」只说直接挂在它下面的：子文件夹里的不往上堆，
                // 否则父层数字越滚越大，和点进去看到的层级对不上
                albumCount = albums.size + innerBuckets.size,
                folderCount = childrenOf[f.id]?.size ?: 0,
                cover = bestImage ?: bestAny,
                mediaCount = visible
            )
        }
    }

    /** 从根到当前文件夹的路径，用于面包屑与标题 */
    fun folderPath(folderId: Long): List<AlbumFolder> {
        if (folderId == 0L) return emptyList()
        val out = ArrayList<AlbumFolder>()
        var cur = folder(folderId)
        var guard = 0
        while (cur != null && guard < 32) {
            out.add(0, cur)
            cur = if (cur.parentId == 0L) null else folder(cur.parentId)
            guard++
        }
        return out
    }

    fun folderPathText(folderId: Long): String =
        folderPath(folderId).joinToString(" / ") { it.name }

    fun createFolder(name: String, parentId: Long = 0L): Long {
        val id = System.currentTimeMillis()
        folders.add(AlbumFolder(id, name, parentId, id))
        persistAlbums()
        return id
    }

    /**
     * 「添加到文件夹」里能选的文件夹：只留用户自己建的。
     *
     * 按真实路径生成的文件夹（搜索页存下来的 DCIM/Camera 之类）和整合出来的文件夹，
     * 内容由目录决定，把它们列进选择列表会一次铺出几十个同名层级，
     * 既选不中想要的那个，也会让人误以为把相册放进去能改变内容归属。
     */
    fun manualFolders(): List<AlbumFolder> =
        folders.filter { it.sourcePath.isBlank() && !inVaultTree(it.id) }

    /**
     * 这个真实目录是不是已经登记成某个应用内文件夹了（不管它现在挂在哪一层）。
     *
     * 用来挡住「幽灵文件夹」：把一个目录文件夹移进私密之后，父目录下面那个物理
     * 子目录还在，`subDirStats` 又会把它列一遍——于是重启后明文目录里仍能看到
     * 一个同名的空文件夹，点进去才发现内容已经被私密收走了。
     */
    fun folderByPath(path: String): AlbumFolder? {
        val key = path.trim().trim('/')
        if (key.isEmpty()) return null
        val forms = pathFormsOf(key)
        if (forms.isEmpty()) return null
        return folders.firstOrNull { f ->
            val p = f.sourcePath.trim().trim('/')
            p.isNotEmpty() && pathFormsOf(p).any { forms.contains(it) }
        }
    }

    fun renameFolder(id: Long, name: String) {
        folder(id)?.name = name
        persistAlbums()
    }

    /** 给文件夹挂上真实目录（搜索页「存到相册列表」用），会立刻落盘 */
    /**
     * 文件夹的 sourcePath 统一存成「相对存储根」（如 `Movies/2024`）。
     *
     * 以前是把传进来的字符串直接 trim 一下就存，于是同一个目录可能存成三种样子：
     * `/storage/emulated/0/Movies`、`storage/emulated/0/Movies`、`Movies`。
     * 目录索引是按相对写法建键的，前两种在匹配时全落空——卡片 0 项、点开空白，
     * 而且在「添加到文件夹」里还会被当成三个不同的文件夹。写入口先统一，从一个方向堵住。
     */
    private fun normalizeFolderPath(path: String): String {
        var p = path.trim().replace('\\', '/').removePrefix("file://").trim('/')
        if (p.isEmpty()) return ""
        @Suppress("DEPRECATION")
        val dev = runCatching {
            android.os.Environment.getExternalStorageDirectory().absolutePath.trim('/')
        }.getOrDefault("storage/emulated/0")
        val devKey = dirKey(dev)
        p = when {
            p.startsWith("sdcard/", ignoreCase = true) -> p.substring(7).trim('/')
            p.length > devKey.length && p.regionMatches(0, devKey, 0, devKey.length, true) ->
                p.substring(devKey.length).trim('/')
            else -> p
        }
        return p
    }

    fun setFolderSource(id: Long, path: String) {
        val f = folders.firstOrNull { it.id == id } ?: return
        f.sourcePath = normalizeFolderPath(path)
        persistAlbums()
    }

    /**
     * 按真实目录取（或新建）一个应用内文件夹，[parentId] 是它在夹层里的上一层。
     *
     * 「从搜索页存到相册列表」的文件夹点进去之后，里面的子目录也要能一层一层往下走。
     * 这里在用户真的点开某个子目录时才把它登记成文件夹——不用提前把整棵目录树都铺进列表。
     */
    fun createFolderForPath(path: String, parentId: Long = 0L): Long {
        val rel = normalizeFolderPath(path)
        if (rel.isEmpty()) return 0L
        // 比较也要用归一后的写法：老数据里可能存着带 storage/emulated/0 前缀的形式，
        // 不归一就会把同一个目录再建一份出来
        folders.firstOrNull { normalizeFolderPath(it.sourcePath).equals(rel, true) }?.let { return it.id }
        val name = rel.substringAfterLast('/').ifBlank { rel }
        val id = createFolder(name, parentId)
        setFolderSource(id, rel)
        return id
    }

    /** 删除文件夹：里面的相册与子文件夹上移到父级，不会丢内容 */
    fun deleteFolder(id: Long) {
        if (isVaultFolder(id)) return
        val target = folder(id) ?: return
        val parent = target.parentId
        folders.filter { it.parentId == id }.forEach { it.parentId = parent }
        userAlbums.filter { it.folderId == id }.forEach { it.folderId = parent }
        bucketTags.values.filter { it.folderId == id }.forEach { it.folderId = parent }
        folders.removeAll { it.id == id }
        persistAlbums()
    }

    /** 移动文件夹（禁止移进自己的子孙里，避免出现环） */
    fun moveFolderTo(id: Long, parentId: Long) {
        if (isVaultFolder(id)) return
        val target = folders.firstOrNull { it.id == id } ?: return
        if (target.parentId == parentId) return
        var p = parentId
        while (p != 0L) {
            if (p == id) return
            p = folders.firstOrNull { it.id == p }?.parentId ?: 0L
        }
        target.parentId = parentId
        /*
         * 移进私密：整棵子树一起收。
         *
         * 用户从搜索页存下来的常常是一个「大目录」（Download、DCIM），
         * 它下面还有好几层子目录、目录里还各自有系统相册。只把最外层那一格
         * 的 parentId 改掉的话，这些子目录和相册仍然挂在根上——
         * 表现就是「移进私密了，相册页里还能看到它们，点进去也还是公开的」。
         */
        if (isVaultFolder(parentId) && target.sourcePath.isNotBlank()) adoptIntoVault(target)
        // 反向：把文件夹移出私密时，单独放进这个子树的媒体要一起放出来，
        // 否则它们既不在私密里、又被 mediaIds 挡住，公共列表永远看不到
        else if (!inVaultTree(id)) releaseVaultMediaUnder(id)
        persistAlbums()
    }

    /**
     * 把 [root]（真实目录）底下的子文件夹、系统相册、自建相册一起收进它的子树。
     *
     * 只在「移进私密文件夹」时调用。收进来之后它们的 folderId 都落在 root 或它的
     * 某个子文件夹上，再借助 [inVaultTree] 的祖先判断，不论多深都算私密，
     * 相册页的根目录也不会再冒出这些卡片。
     */
    private fun adoptIntoVault(root: AlbumFolder) {
        val rootForms = pathFormsOf(root.sourcePath)
        if (rootForms.isEmpty() || rootForms.any { it.isEmpty() }) return

        fun insidePath(p: String, parent: String): Boolean {
            val pf = pathFormsOf(parent)
            val cf = pathFormsOf(p)
            return pf.any { q -> q.isNotEmpty() && cf.any { c -> c != q && c.startsWith("$q/") } }
        }

        // ① 按路径登记过的子孙文件夹：把还挂在外面的重新挂到最近的长辈下面
        val inside = folders
            .filter { it.id != root.id && it.sourcePath.isNotBlank() && insidePath(it.sourcePath, root.sourcePath) }
            .sortedBy { it.sourcePath.length }
        for (f in inside) {
            if (inVaultTree(f.id)) continue
            val parent = inside.lastOrNull { other ->
                other !== f && other.sourcePath.length < f.sourcePath.length &&
                    insidePath(f.sourcePath, other.sourcePath)
            } ?: root
            f.parentId = parent.id
        }

        // ② 目录里的系统相册：按「成员所在的目录」挂到最贴近的那一层
        for ((key, tag) in bucketTags.entries.toList()) {
            if (inVaultTree(tag.folderId)) continue
            val bid = key.removePrefix("bucket:").toLongOrNull() ?: continue
            val list = items.filter { it.bucketId == bid }
            if (list.isEmpty() || !list.all { itemUnderPath(it, rootForms) }) continue
            tag.folderId = ownerFolderOf(list.first(), root, inside)
        }

        // ③ 自建相册：成员全在这个目录里的，也一起收进来
        for (a in userAlbums) {
            if (inVaultTree(a.folderId)) continue
            val members = a.mediaIds.mapNotNull { byId[it] }
            if (members.isEmpty() || !members.all { itemUnderPath(it, rootForms) }) continue
            a.folderId = ownerFolderOf(members.first(), root, inside)
        }
    }

    /** [m] 应该归到 root 子树里的哪一格：最深的那层匹配目录，否则 root 自己 */
    private fun ownerFolderOf(m: MediaItem, root: AlbumFolder, inside: List<AlbumFolder>): Long {
        var best: AlbumFolder? = null
        for (f in inside) {
            if (itemUnderPath(m, pathFormsOf(f.sourcePath))) best = f
        }
        return best?.id ?: root.id
    }

    fun moveAlbum(albumId: Long, folderId: Long) {
        val album = userAlbums.firstOrNull { it.id == albumId } ?: return
        if (album.folderId == folderId) return
        album.folderId = folderId
        persistAlbums()
    }

    // ---------------- 系统相册的应用内归档（不改手机存储） ----------------

    /**
     * 把系统相册放进应用内文件夹。只写一条映射，
     * MediaStore 里那个文件夹的真实路径、名字、里面的文件都完全不动。
     */
    fun moveBucket(key: String, folderId: Long) {
        if (!key.startsWith("bucket:")) return
        val tag = bucketTags.getOrPut(key) { BucketTag(key) }
        if (tag.folderId == folderId) return
        tag.folderId = folderId
        persistAlbums()
    }

    /** 只改 Luma 内的显示名，系统里的文件夹名不变 */
    fun renameBucket(key: String, alias: String) {
        if (!key.startsWith("bucket:")) return
        val tag = bucketTags.getOrPut(key) { BucketTag(key) }
        tag.alias = alias.trim()
        persistAlbums()
    }

    /**
     * 换封面。自建相册与系统相册都支持：只记一个 mediaId，
     * 不复制文件；如果这张图之后被删了，相册会自动退回「第一张」。
     */
    fun setCover(ref: AlbumRef, mediaId: Long) {
        if (ref.isVirtual) return
        if (ref.isUser) {
            val album = userAlbums.firstOrNull { it.id == ref.userAlbumId } ?: return
            album.coverId = mediaId
        } else {
            val tag = bucketTags.getOrPut(ref.key) { BucketTag(ref.key) }
            tag.coverId = mediaId
        }
        persistAlbums()
    }

    /** 是否改过显示名（用于决定要不要显示「恢复系统相册名」） */
    fun hasBucketAlias(key: String): Boolean =
        bucketTags[key]?.alias?.isNotBlank() == true

    /** 恢复成系统给的相册名 */
    fun restoreBucketName(key: String) {
        val tag = bucketTags[key] ?: return
        tag.alias = ""
        persistAlbums()
    }

    /** 统一入口：自建相册与系统相册都能移动到文件夹（也包含私密文件夹） */
    fun moveToFolder(ref: AlbumRef, folderId: Long) {
        if (ref.isVirtual) return
        if (ref.isUser) moveAlbum(ref.userAlbumId, folderId) else moveBucket(ref.key, folderId)
    }

    // ---------------- 搜索 ----------------

    /**
     * 「目录 → 媒体」的一次性索引。
     *
     * 以前 [mediaInPath] / [subDirsOf] 每被调用一次就把整个媒体库扫一遍，还要给每条媒体
     * 现算三四种路径写法。搜索页列一个目录的子文件夹时，是**每个子文件夹各调一次**
     * （主界面列子文件夹时还要再调两次：一次取封面、一次数数量），几千张照片、几十个
     * 子目录，累起来就是几十万次字符串比较，主线程直接卡住。
     *
     * 现在只建一次：一条媒体最多挂到 3 个 key 下面，之后按目录取就是查表 + 拼接。
     * 用 `visibleItems` 的**实例**做失效判断（它自己带缓存，重建时一定是新对象），
     * 比 dataVersion 更准——私密文件夹变动也会重建它。
     */
    private class DirIndex(val map: HashMap<String, MutableList<MediaItem>>) {
        /** 排好序的目录名：遍历顺序稳定，封面不会来回跳；排序只做一次 */
        val keys: List<String> = map.keys.sorted()
    }

    private var dirIndexOwner: List<MediaItem>? = null
    private var dirIndexCache: DirIndex? = null

    /** 含私密内容的目录索引：只有「在私密文件夹里浏览按路径收进来的目录」时才用 */
    private var fullIndexVersion = -1L
    private var fullIndexCache: DirIndex? = null

    private fun buildIndex(pool: List<MediaItem>): DirIndex {
        val map = HashMap<String, MutableList<MediaItem>>(pool.size / 2 + 16)
        for (m in pool) {
            for (d in dirFormsOf(m)) {
                map.getOrPut(d) { ArrayList(4) }.add(m)
            }
        }
        return DirIndex(map)
    }

    private fun dirIndex(includeVault: Boolean = false): DirIndex {
        if (includeVault) {
            val cached = fullIndexCache
            if (cached != null && fullIndexVersion == dataVersion) return cached
            val built = buildIndex(items)
            fullIndexCache = built
            fullIndexVersion = dataVersion
            return built
        }
        val pool = visibleItems
        val cached = dirIndexCache
        if (cached != null && dirIndexOwner === pool) return cached
        val built = buildIndex(pool)
        dirIndexOwner = pool
        dirIndexCache = built
        return built
    }

    /**
     * 某个真实目录下的媒体。
     * [deep] = true 时包含子目录（搜索框里输入路径时用这个，「这个文件夹下面的所有内容」）。
     * [limit] > 0 表示只要前几项（封面、预览用），凑够就停，不必把整棵子树都拼出来。
     */
    fun mediaInPath(
        path: String,
        deep: Boolean = true,
        limit: Int = 0,
        includeVault: Boolean = false
    ): List<MediaItem> {
        val pool = if (includeVault) items else visibleItems
        val forms = pathFormsOf(path)
        if (forms.isEmpty() || forms.any { it.isEmpty() }) {
            return if (limit > 0 && limit < pool.size) pool.subList(0, limit) else pool
        }
        val index = dirIndex(includeVault)
        val out = LinkedHashMap<Long, MediaItem>()
        if (!deep) {
            for (q in forms) {
                val list = index.map[q] ?: continue
                for (m in list) {
                    out[m.id] = m
                    if (limit > 0 && out.size >= limit) return out.values.toList()
                }
            }
            return out.values.toList()
        }
        for (k in index.keys) {
            val hit = forms.any { q -> k == q || k.startsWith("$q/") }
            if (!hit) continue
            val list = index.map[k] ?: continue
            for (m in list) {
                out[m.id] = m
                if (limit > 0 && out.size >= limit) return out.values.toList()
            }
        }
        return out.values.toList()
    }

    /** 某个目录的直接子目录（相对路径，可直接再喂回 [mediaInPath]） */
    fun subDirsOf(path: String, includeVault: Boolean = false): List<String> {
        val base = path.trim().trim('/')
        val forms = pathFormsOf(base)
        if (forms.isEmpty()) return emptyList()
        val index = dirIndex(includeVault)
        // 同一层里名字唯一：一个目录可能同时以「相对公共根」和「相对存储根」两种写法
        // 挂在索引里，按名字去重，否则界面上会看到两个一模一样的子文件夹。
        val out = LinkedHashMap<String, String>()
        for (k in index.keys) {
            val hit = forms.firstOrNull { q -> q.isEmpty() || k == q || k.startsWith("$q/") }
                ?: continue
            val rest = if (hit.isEmpty()) k else k.substring(hit.length).trimStart('/')
            if (rest.isEmpty()) continue
            val name = rest.substringBefore('/')
            if (name.isEmpty() || out.containsKey(name)) continue
            out[name] = if (base.isEmpty()) name else "$base/$name"
        }
        return out.values.toList()
    }

    /** 一个子目录的摘要：项数（含更深层）与封面 */
    class DirStat(val path: String, val count: Int, val cover: MediaItem?)

    /**
     * 一次遍历拿到某目录下**所有**子目录的项数与封面。
     *
     * 搜索页和相册页列子文件夹时，以前是「每个子目录各调一次 [mediaInPath]」，一个
     * 有几十个子目录、上千张照片的目录就要扫几十遍，列表出来之前界面是僵的。
     * 这里只走一遍已经建好的索引，按子目录名把 id 归并起来（用 id 去重，
     * 因为同一个媒体会同时挂在「相对公共根」和「相对存储根」两个 key 下）。
     */
    fun subDirStats(path: String, includeVault: Boolean = false): List<DirStat> {
        val base = path.trim().trim('/')
        val forms = pathFormsOf(base)
        if (forms.isEmpty()) return emptyList()
        val index = dirIndex(includeVault)
        val ids = LinkedHashMap<String, HashSet<Long>>()
        // 两层封面：`direct` 是「这个文件夹里自己就有的」，`deep` 是往下沉找到的。
        // 只认 `direct` 的话，像 DCIM / 微信相册这种**自己不放文件、文件都在下一层**
        // 的目录就没有封面可用——表现为「没点开过的文件夹永远是灰图标，点开一次才有
        // 缩略图」（点开时那边是按目录取第一张，不走这段逻辑）。
        val direct = HashMap<String, MediaItem>()
        val deep = HashMap<String, MediaItem>()
        for (k in index.keys) {
            val hit = forms.firstOrNull { q -> q.isEmpty() || k == q || k.startsWith("$q/") }
                ?: continue
            val rest = if (hit.isEmpty()) k else k.substring(hit.length).trimStart('/')
            if (rest.isEmpty()) continue
            val name = rest.substringBefore('/')
            if (name.isEmpty()) continue
            val list = index.map[k] ?: continue
            val bucket = ids.getOrPut(name) { HashSet(list.size.coerceAtLeast(4)) }
            for (m in list) bucket.add(m.id)
            // 封面优先用照片（视频首帧常常是黑的，看着像没加载出来）
            val pick = list.firstOrNull { !it.isVideo } ?: list.firstOrNull() ?: continue
            if (rest == name) {
                if (!direct.containsKey(name)) direct[name] = pick
            } else if (!deep.containsKey(name)) {
                deep[name] = pick
            }
        }
        return ids.map { (name, set) ->
            DirStat(
                if (base.isEmpty()) name else "$base/$name",
                set.size,
                direct[name] ?: deep[name]
            )
        }
    }

    /**
     * 一个媒体所在目录的**所有可能写法**。
     *
     * 同一个目录会被写成好几种样子：
     * · [dirOf] 用的是「相对公共根」，而那个公共根是**推算出来的**——可能推成
     *   `DCIM`、也可能推成 `Download`，取决于用户相册里都有什么；
     * · MediaStore 的 `RELATIVE_PATH` 是「相对存储卷根」的 `DCIM/Camera`；
     * · 用户从搜索框粘进来的可能是 `/storage/emulated/0/DCIM/Camera`。
     *
     * 以前只拿一种形式去比，于是「从搜索页存到相册列表」的文件夹名字对了、
     * 点进去却是空的——因为两边差着公共根那一段。
     */
    /**
     * 设备存储根（`storage/emulated/0`）。
     *
     * `Environment.getExternalStorageDirectory()` 是系统调用，而 [dirFormsOf] /
     * [pathFormsOf] 在识别私密内容时会对**每一条媒体**调用一次——几千条就是几千次
     * 系统调用。它在一个进程里不会变，取一次存着。
     */
    private val deviceRoot: String by lazy {
        @Suppress("DEPRECATION")
        runCatching {
            android.os.Environment.getExternalStorageDirectory().absolutePath.trim('/')
        }.getOrDefault("storage/emulated/0")
    }

    private val deviceKey: String by lazy { dirKey(deviceRoot) }

    /** 往写法列表里加一项，顺手去重（最多 4 项，不值得为此建一个 HashSet） */
    private fun addForm(out: MutableList<String>, value: String) {
        if (value.isNotEmpty() && !out.contains(value)) out.add(value)
    }

    private fun dirFormsOf(item: MediaItem): List<String> {
        val out = ArrayList<String>(4)
        addForm(out, dirKey(dirOf(item)))
        val abs = item.path.substringBeforeLast('/').trim('/')
        if (abs.isNotEmpty()) {
            addForm(out, dirKey(abs))
            VOLUME_PREFIX.find(abs)?.let { addForm(out, dirKey(it.groupValues[1])) }
            // 再补一份绝对写法。文件夹的 sourcePath 有可能是 /storage/emulated/0/...，
            // 只登记相对键的话，绝对写法的查询永远命不中（见 pathFormsOf 里的说明）。
            // 两个方向都登记，任意一种写法进来都能对上。
            if (!abs.startsWith(deviceRoot, ignoreCase = true)) {
                addForm(out, dirKey("$deviceRoot/$abs"))
            }
        }
        return out
    }

    /** 用户输入/保存的路径 → 一组可比较的写法（存储根、公共根都裁一遍） */
    private fun pathFormsOf(path: String): List<String> {
        val raw = path.trim().replace('\\', '/').removePrefix("file://").trim('/')
        val out = ArrayList<String>(4)
        addForm(out, dirKey(raw))
        val devKey = deviceKey
        /*
         * 这里以前拿 `device`（带前导斜杠，如 /storage/emulated/0）去比已经被 trim 掉
         * 斜杠的 `raw`，两边第一个字符就不一样，条件永远不成立。
         *
         * 后果很具体：文件夹的 sourcePath 一旦存成绝对路径（storage/emulated/0/Movies/X），
         * 这里就只剩绝对写法这一种 form；而目录索引的键全部是相对写法（movies/x）。
         * 两边永远匹配不上，于是这类文件夹：卡片 0 项、没有封面、点进去一片空白，
         * 私密里的内容还会漏到公共列表（hiddenIds 的目录判定同样失配）。
         * 偏偏「修复」是直接扫盘、另建相册记录，不走这套匹配，所以修一次就好一次，
         * 下次启动/刷新又回到空白——这就是「每次打开都要修复」的真正原因。
         */
        if (raw.length >= devKey.length && raw.regionMatches(0, devKey, 0, devKey.length, true)) {
            addForm(out, raw.substring(devKey.length).trim('/').lowercase(java.util.Locale.ROOT))
        }
        // 公共根是设备根下面的一段时，再把它裁掉一次
        val root = pathRoot().trim('/')
        val rootKey = dirKey(root)
        if (rootKey.isNotEmpty() && rootKey.startsWith("$devKey/")) {
            val rootRel = rootKey.substring(devKey.length + 1)
            // 先快照：循环里会往 out 里加东西
            val snapshot = ArrayList(out)
            for (f in snapshot) {
                if (f.startsWith("$rootRel/")) addForm(out, f.substring(rootRel.length + 1))
            }
        }
        return out
    }


    /** 按名字找文件夹（相册页里的应用内文件夹） */
    fun searchFolders(q: String): List<AlbumFolder> =
        folders.filter { it.name.contains(q, ignoreCase = true) && !inVaultTree(it.id) }

    /**
     * 全量搜索用的一次性结果。
     * 文件和相册分开返回，方便界面分区展示。
     */
    class SearchHits(
        val files: List<MediaItem>,
        val albums: List<AlbumRef>,
        val folders: List<AlbumFolder>
    ) {
        val isEmpty: Boolean get() = files.isEmpty() && albums.isEmpty() && folders.isEmpty()
    }

    fun searchByName(q: String, limit: Int = 300): SearchHits {
        val key = q.trim()
        if (key.isEmpty()) return SearchHits(emptyList(), emptyList(), emptyList())
        val files = ArrayList<MediaItem>(64)
        for (m in visibleItems) {
            if (m.name.contains(key, ignoreCase = true)) {
                files.add(m)
                if (files.size >= limit) break
            }
        }
        val albums = (userAlbumRefs() + bucketAlbums())
            .filter { it.name.contains(key, ignoreCase = true) && !it.isVirtual }
            .sortedByDescending { it.count }
        return SearchHits(files.sortedByDescending { it.sortTime }, albums, searchFolders(key))
    }

    // ---------------- 按真实存储路径整合相册 ----------------

    /**
     * 一个相册在手机存储里的真实目录（相对存储根，不带首尾斜杠）。
     * 系统相册取 bucket 里第一条媒体的 RELATIVE_PATH；自建相册取第一张图所在目录。
     * 拿不到就是空串——比如照片来自 .nomedia 补回来的条目、没有路径信息。
     */
    fun albumPathOf(ref: AlbumRef): String {
        if (ref.isVirtual) return ""
        if (ref.isBucket) {
            val bid = ref.key.removePrefix("bucket:").toLongOrNull() ?: return ""
            return bucketDirPath(bid).trim('/')
        }
        if (ref.isUser) {
            val a = userAlbums.firstOrNull { it.id == ref.userAlbumId } ?: return ""
            val first = a.mediaIds.firstNotNullOfOrNull { byId[it] } ?: return ""
            return dirOf(first).trim('/')
        }
        return ""
    }

    /**
     * 若干相册的**最深公共母文件夹**。
     *
     * 例：`A/B/C` 与 `A/B/D` → `A/B`。
     * 注意返回的是公共前缀本身（也就是「母文件夹」），不是它的上一层。
     */
    fun commonParentPath(refs: Collection<AlbumRef>): String {
        val paths = refs.map { albumPathOf(it) }.filter { it.isNotBlank() }
        if (paths.isEmpty()) return ""
        var parts = paths[0].split('/').filter { it.isNotEmpty() }
        for (p in paths.drop(1)) {
            val other = p.split('/').filter { it.isNotEmpty() }
            val n = minOf(parts.size, other.size)
            var i = 0
            while (i < n && parts[i].equals(other[i], ignoreCase = true)) i++
            parts = parts.subList(0, i)
            if (parts.isEmpty()) return ""
        }
        return parts.joinToString("/")
    }

    /**
     * 把选中的相册整合成一个文件夹。
     *
     * 文件夹名取最深公共母目录的最后一段：`A/B/C` + `A/B/D` → 名为「B」的文件夹，
     * 相册 C、D 归到它下面，界面上的层级就和手机里的目录结构一致了。
     *
     * **只改应用内的 folderId，手机里的目录一个都不动。**
     *
     * [keepStructure] = true：同时把文件夹绑到真实目录（和搜索页「存到相册列表」一个效果），
     * 点进去能一层层下钻看到目录里真实的内容；
     * false：只做应用内归类，里面就是被移进来的这些相册。
     *
     * 已经存在同一个真实路径的文件夹时**直接复用它**，不再生成第二个同名文件夹。
     *
     * 返回文件夹 id；找不到公共母目录（比如跨了不同的存储卷）时返回 0。
     */
    fun mergeAlbumsIntoFolder(refs: Collection<AlbumRef>, keepStructure: Boolean = false): Long {
        if (refs.size < 2) return 0L
        val common = commonParentPath(refs)
        if (common.isBlank()) return 0L
        val name = common.substringAfterLast('/').ifBlank { "整合文件夹" }
        // 同路径复用：以前每次都 createFolder，整合两次就会冒出两个「B」。
        // 但不能复用私密里的同名目录：那会把公共相册直接塞进私密，内容静默消失
        val id = folders.firstOrNull { it.sourcePath.equals(common, true) && !inVaultTree(it.id) }?.id
            ?: createFolder(name, 0L).also { newId ->
                folders.firstOrNull { it.id == newId }?.sourcePath = common
            }
        // 绑定了真实目录的文件夹，内容由目录决定，再把相册塞进去只会重复显示
        if (!keepStructure) refs.forEach { moveToFolder(it, id) }
        persistAlbums()
        return id
    }

    /** 解散整合出来的文件夹：里面的相册与子文件夹回到它的父级，和删除文件夹同一套语义 */
    /**
     * 解散文件夹：**连同它脚下的所有子文件夹一起解散**。
     *
     * 以前只把「直接子文件夹」上移到父级，于是搜索页保存进来的那种多层目录
     * （DCIM → Camera → 2024 → …）解散一次只掉一层，剩下的还得逐个往下删。
     * 现在把整棵子树收掉，里面的相册与系统相册统一放回被解散文件夹的父级——
     * 归类没了，照片一张都不动。
     *
     * 返回被移除的文件夹个数（含自己），方便界面报个数。
     */
    fun dissolveFolder(id: Long): Int {
        if (isVaultFolder(id)) return 0
        val root = folder(id) ?: return 0
        val parent = root.parentId
        if (isVaultFolder(parent)) return 0
        val doomed = LinkedHashSet<Long>()
        fun collect(fid: Long, depth: Int) {
            if (depth > 64 || !doomed.add(fid)) return
            for (f in folders) {
                // 私密文件夹是虚拟节点，不能被顺手带走
                if (f.parentId == fid && !isVaultFolder(f.id)) collect(f.id, depth + 1)
            }
        }
        collect(id, 0)
        for (a in userAlbums) if (doomed.contains(a.folderId)) a.folderId = parent
        for (t in bucketTags.values) if (doomed.contains(t.folderId)) t.folderId = parent
        folders.removeAll { doomed.contains(it.id) }
        persistAlbums()
        return doomed.size
    }

    /** 这个文件夹下面（不含自己）总共有多少层子文件夹——解散前给用户一个准数 */
    fun subFolderCountDeep(folderId: Long): Int {
        var n = 0
        val seen = HashSet<Long>()
        fun walk(fid: Long, depth: Int) {
            if (depth > 64) return
            for (f in folders) {
                if (f.parentId != fid || isVaultFolder(f.id) || !seen.add(f.id)) continue
                n++
                walk(f.id, depth + 1)
            }
        }
        walk(folderId, 0)
        return n
    }

    /** 文件夹里所有的相册（含子文件夹递归）——用于统计 */
    fun albumCountDeep(folderId: Long): Int =
        albumsIn(folderId).size + foldersIn(folderId).sumOf { albumCountDeep(it.id) }

    fun albumName(key: String): String {
        if (isVaultMediaKey(key)) return VAULT_MEDIA_NAME
        if (key.startsWith("bucket:")) {
            bucketTags[key]?.alias?.takeIf { it.isNotBlank() }?.let { return it }
            val bid = key.removePrefix("bucket:").toLongOrNull()
            return items.firstOrNull { it.bucketId == bid }?.bucketName ?: "相册"
        }
        val id = key.removePrefix("user:").toLongOrNull()
        return userAlbums.firstOrNull { it.id == id }?.name ?: "相册"
    }

    // ---------------- 加载 ----------------

    /** 从本地缓存恢复（秒开），返回是否有可用缓存 */
    suspend fun loadFromCache(): Boolean = withContext(Dispatchers.IO) {
        // 优先二进制索引；没有（首次升级 / 损坏）才退回老的 JSON
        val snap = LumaStore.loadIndexBin(app)
        val cached = snap?.items ?: LumaStore.loadIndex(app)
        if (cached.isEmpty()) return@withContext false
        items = dropRealHidden(dedupeByIdentity(cached))
        rebuildIndex()
        // 这份就是磁盘上的内容，别在第一次刷新时又原样写一遍
        savedStamp = indexStamp
        // 把「写这份缓存时媒体库的指纹」也接上：
        // 启动时用它和当前媒体库比一次，对得上就完全跳过全量扫描
        if (snap != null && snap.sig >= 0L) lastLibrarySig = snap.sig
        withContext(Dispatchers.Main) { notifyChanged() }
        true
    }

    /** 全量扫描系统媒体库 */
    suspend fun refresh(onProgress: ((Int) -> Unit)? = null): Int =
        refreshLock.withLock { refreshLocked(onProgress) }

    /**
     * 只在「媒体库真的变了」时才重扫。
     *
     * 为什么需要：插入一张照片会触发不止一次 MediaStore 通知，导出视频、编辑保存
     * 更是连着写十几条。以前每条通知都直接 `refresh()`，等于一次操作做十几次全量扫描，
     * 每次都要读全表、扫 .nomedia 目录、把整个索引 JSON 写回磁盘——越用越卡就是这里来的。
     *
     * 现在先用一条只有两列的轻量查询算个指纹（条数 + 修改时间之和），
     * 指纹没变就直接返回，一个字节的索引都不写。
     */
    suspend fun refreshIfLibraryChanged(
        debounce: Long = 0L,
        onProgress: ((Int) -> Unit)? = null
    ): Boolean = refreshLock.withLock {
        if (debounce > 0L) delay(debounce)
        val sig = runCatching { lightSignature() }.getOrDefault(-1L)
        if (sig >= 0L && sig == lastLibrarySig && items.isNotEmpty()) {
            /*
             * 媒体库没变，但日期补偿账本里可能还挂着记录。
             *
             * 以前这里直接返回 false：还原走 plainRestore 时根本不建媒体库行，
             * 指纹自然不会变，于是 apply 永远轮不到，日期就一直修不回来。
             * 这里只补账本、不做全量扫描，开销就是几条 query，可以忽略。
             */
            val fixed = runCatching { RestoreMeta.apply(app, items) }.getOrDefault(0)
            if (fixed > 0) withContext(Dispatchers.Main) { notifyChanged() }
            false
        } else {
            refreshLocked(onProgress)
            true
        }
    }

    private suspend fun refreshLocked(onProgress: ((Int) -> Unit)?): Int = withContext(Dispatchers.IO) {
        val scanned = try {
            scanMediaStore()
        } catch (t: Throwable) {
            emptyList()
        }
        // 上一轮里「从磁盘读进来的条目」（file://），只要文件还在磁盘上就接着留着。
        // 少了这一步，「从磁盘重建」装回来的内容会在下一次刷新时被整体覆盖掉。
        val kept = try {
            keepDiskItems(scanned)
        } catch (t: Throwable) {
            emptyList()
        }
        val base = if (kept.isEmpty()) scanned else scanned + kept
        // 被 .nomedia 藏起来的目录媒体库已经不收录了，这里直接从磁盘补回来
        val merged = try {
            // 带上上一轮的索引：补回来的条目沿用原来的 id / 相册归属 / 宽高，
            // 否则会被当成「打不开的媒体」藏起来
            Nomedia.merge(app, base, items)
        } catch (t: Throwable) {
            base
        }
        // 最后一层保险：相册/私密里还记着、但这一轮没扫到的条目，
        // 只要文件还在磁盘上就从磁盘补回来（见 restoreReferenced）
        val full = try {
            restoreReferenced(merged)
        } catch (t: Throwable) {
            merged
        }
        // 指纹要在落盘之前算好：索引文件和指纹一起存，下次启动才敢跳过重扫
        val sig = runCatching { lightSignature() }.getOrDefault(-1L)
        if (full.isNotEmpty() || items.isEmpty()) {
            // 先按「路径 → id」账本比对一次：同一个文件如果换了 MediaStore id，
            // 把相册/封面/私密里的旧 id 迁到新 id 上，再重建索引。
            val remap = try {
                IdLedger.sync(app, full)
            } catch (t: Throwable) {
                emptyMap()
            }
            items = full
            rebuildIndex()
            if (remap.isNotEmpty()) applyIdRemap(remap)
            // 同一份文件在索引里只留一条：私密目录的条目有两套来源，去重键对不上时
            // 会被反复补成新记录，表现就是「私密里的图片越来越多、越滑越卡」。
            val cleaned = dropRealHidden(dedupeByIdentity(full))
            if (cleaned.size != full.size) {
                items = cleaned
                rebuildIndex()
            }
            persistIndexIfChanged(items, sig)
            withContext(Dispatchers.Main) { notifyChanged() }
        }
        // 扫完顺手把「可疑但还没验过」的读一遍（只在开关打开时做，后台限时）
        runCatching { BrokenMedia.verifySoon(app, items) }
        /*
         * 还原后日期补偿。
         *
         * 文件搬出原路径时，媒体库里那一行（含 DATE_ADDED / DATE_TAKEN）就没了；
         * 还原时我们显式写回去，但系统可能无视、也可能重扫时把行重建一遍。
         * 这一步把还挂着的记录尽量压回媒体库，核对通过才删。
         *
         * 必须放在扫描之后：文件还没被系统收录时什么也做不了，留着等下一轮。
         */
        val dateFixed = runCatching { RestoreMeta.apply(app, items) }.getOrDefault(0)
        if (dateFixed > 0) {
            // 时间字段变了：排序与「按日期分组」都会变，重画一次
            withContext(Dispatchers.Main) { notifyChanged() }
        }
        lastLibrarySig = sig
        onProgress?.invoke(items.size)
        items.size
    }

    /**
     * 媒体库的轻量指纹：条数 + 所有 DATE_MODIFIED 之和。
     * 只查两列，几千条也就几毫秒，比一次全量扫描便宜两个数量级。
     */
    private fun lightSignature(): Long {
        var count = 0L
        var sum = 0L
        val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_MODIFIED)
        for (uri in arrayOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        )) {
            runCatching {
                app.contentResolver.query(uri, cols, null, null, null)?.use { c ->
                    count += c.count.toLong()
                    val di = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                    while (c.moveToNext()) sum += c.getLong(di)
                }
            }
        }
        return count * 4_000_000_000L + (sum and 0xFFFFFFFFL)
    }

    /**
     * 保留上一轮里「从磁盘读进来的条目」（`file://`）。
     *
     * 媒体库看不到这些文件（`.nomedia` 隐藏、索引损坏），但文件还在磁盘上，
     * 那就继续用它们。只有文件真的被删了才丢掉。
     * 媒体库这一轮已经收录的（同路径）以媒体库那条为准，避免一份文件两条记录。
     */
    private fun keepDiskItems(scanned: List<MediaItem>): List<MediaItem> {
        if (items.isEmpty()) return emptyList()
        val seen = HashSet<String>(scanned.size * 2)
        for (m in scanned) {
            val d = Nomedia.absoluteDirOf(m) ?: continue
            seen.add("$d/${m.name}".lowercase(java.util.Locale.ROOT))
        }
        val out = ArrayList<MediaItem>()
        for (m in items) {
            if (m.uri.scheme != "file") continue
            val d = Nomedia.absoluteDirOf(m) ?: continue
            val key = "$d/${m.name}".lowercase(java.util.Locale.ROOT)
            if (seen.contains(key)) continue
            val f = java.io.File(d, m.name)
            if (!f.isFile || f.length() <= 0L) continue
            seen.add(key)
            out.add(m)
        }
        return out
    }

    /**
     * 把「引用还在、但这一轮扫描没扫到」的条目从磁盘补回来。
     *
     * 为什么需要：相册和私密文件夹记的是媒体 id。如果某个条目暂时从媒体库里消失
     * （`.nomedia` 隐藏、扫描还没跑完、媒体库索引被清），相册里就会出现「少了几张 /
     * 整个文件夹空了」。用户看到的就是文件丢了。
     *
     * 这里只处理**还被引用着**的 id，而且必须文件真的还在磁盘上，所以不会把
     * 用户主动删掉的东西复活。补回来的条目直接用 `file://` 读盘，不依赖媒体库。
     */
    private fun restoreReferenced(scanned: List<MediaItem>): List<MediaItem> {
        if (scanned.isEmpty()) return scanned // 没权限或扫描失败，这一轮别动
        if (items.isEmpty()) return scanned
        val present = HashSet<Long>(scanned.size)
        for (m in scanned) present.add(m.id)
        val wanted = LinkedHashSet<Long>()
        for (a in userAlbums) for (id in a.mediaIds) if (!present.contains(id)) wanted.add(id)
        for (id in vault.mediaIds) if (!present.contains(id)) wanted.add(id)
        for (id in vault.decoyMediaIds) if (!present.contains(id)) wanted.add(id)
        if (wanted.isEmpty()) return scanned

        val extra = ArrayList<MediaItem>(wanted.size)
        for (m in items) {
            if (!wanted.contains(m.id)) continue
            // 上一轮的 path/name 保留着原始大小写，直接拼出真实文件
            val dir = Nomedia.absoluteDirOf(m) ?: continue
            val f = java.io.File(dir, m.name)
            if (!f.isFile || f.length() <= 0L) continue
            extra.add(
                m.copy(
                    uri = Uri.fromFile(f),
                    size = f.length(),
                    dateModified = f.lastModified()
                )
            )
        }
        if (extra.isEmpty()) return scanned
        return (scanned + extra).sortedByDescending { it.sortTime }
    }

    /** 相册修复用：当前所有系统相册记录 */
    fun allBucketTags(): List<BucketTag> = bucketTags.values.toList()

    /**
     * 把「从磁盘重建」的结果合并进来。
     *
     * 只做加法：新条目追加进列表、新相册记录补进 [bucketTags]，
     * 不删除任何已有条目或用户相册。
     */
    fun applyRepair(extraItems: List<MediaItem>, newTags: List<BucketTag>): Int {
        for (t in newTags) bucketTags[t.key] = t
        if (extraItems.isNotEmpty()) {
            val merged = ArrayList<MediaItem>(items.size + extraItems.size)
            merged.addAll(items)
            merged.addAll(extraItems)
            items = merged.sortedByDescending { it.sortTime }
            rebuildIndex()
            val remap = try {
                IdLedger.sync(app, items)
            } catch (t: Throwable) {
                emptyMap()
            }
            if (remap.isNotEmpty()) applyIdRemap(remap)
            persistIndexIfChanged(items, lastLibrarySig)
        }
        invalidateVaultCaches()
        if (newTags.isNotEmpty()) LumaStore.saveBucketTags(app, bucketTags.values.toList())
        notifyChanged()
        return extraItems.size
    }

    /**
     * 把「旧 id → 新 id」应用到所有引用上：自建相册成员、相册封面、系统相册的自定义封面、
     * 私密文件夹里的照片视频。
     *
     * 只有旧 id **已经不在**当前媒体列表里时才迁移，避免 id 被系统复用时把别人的东西挪过来。
     */
    private fun applyIdRemap(remap: Map<Long, Long>) {
        fun bump(id: Long): Long {
            if (byId.containsKey(id)) return id
            val next = remap[id] ?: return id
            return if (byId.containsKey(next)) next else id
        }

        var albumsChanged = false
        for (a in userAlbums) {
            if (a.mediaIds.isNotEmpty()) {
                val next = LinkedHashSet<Long>(a.mediaIds.size)
                var hit = false
                for (id in a.mediaIds) {
                    val n = bump(id)
                    if (n != id) hit = true
                    next.add(n)
                }
                if (hit) {
                    a.mediaIds.clear()
                    a.mediaIds.addAll(next)
                    albumsChanged = true
                }
            }
            if (a.coverId != 0L) {
                val n = bump(a.coverId)
                if (n != a.coverId) {
                    a.coverId = n
                    albumsChanged = true
                }
            }
        }

        var tagsChanged = false
        for (tag in bucketTags.values) {
            if (tag.coverId != 0L) {
                val n = bump(tag.coverId)
                if (n != tag.coverId) {
                    tag.coverId = n
                    tagsChanged = true
                }
            }
        }

        var vaultChanged = false
        for (set in listOf(vault.mediaIds, vault.decoyMediaIds)) {
            if (set.isEmpty()) continue
            val next = LinkedHashSet<Long>(set.size)
            var hit = false
            for (id in set) {
                val n = bump(id)
                if (n != id) hit = true
                next.add(n)
            }
            if (hit) {
                set.clear()
                set.addAll(next)
                vaultChanged = true
            }
        }

        if (albumsChanged) LumaStore.saveAlbums(app, userAlbums)
        if (tagsChanged) LumaStore.saveBucketTags(app, bucketTags.values.toList())
        if (vaultChanged) VaultStore.save(app, vault)
        if (albumsChanged || vaultChanged) {
            rebuildMembership()
            invalidateVaultCaches()
        }
    }

    /**
     * 同一份文件在同一份索引里只留一条记录。
     *
     * 私密目录的条目有两个来源：媒体库残留行（`content://`）和磁盘补回（`file://`），
     * 两边算 id 的规则不同。只要 `path` 字段的写法差一点（结尾斜杠、大小写、
     * 卷名写法），去重键就对不上，同一张图会被反复当成「新文件」补进来一份。
     * 表现就是私密里的图片只增不减、越滑越卡，重建索引之后才恢复正常。
     *
     * 保留优先级：能走媒体库的那条 > 正数 id > 先来的那条。
     */
    private fun dedupeByIdentity(list: List<MediaItem>): List<MediaItem> {
        if (list.size < 2) return list
        val at = HashMap<String, Int>(list.size * 2)
        val out = ArrayList<MediaItem>(list.size)
        for (m in list) {
            val key = originKeyOf(m)
            if (key.isEmpty()) {
                out.add(m)
                continue
            }
            val idx = at[key]
            if (idx == null) {
                at[key] = out.size
                out.add(m)
            } else if (betterIdentity(out[idx], m) === m) {
                out[idx] = m
            }
        }
        return if (out.size == list.size) list else out
    }

    private fun betterIdentity(a: MediaItem, b: MediaItem): MediaItem = when {
        a.uri.scheme != "file" && b.uri.scheme == "file" -> a
        a.uri.scheme == "file" && b.uri.scheme != "file" -> b
        a.id > 0 && b.id <= 0 -> a
        a.id <= 0 && b.id > 0 -> b
        else -> a
    }

    /** 已经搬进真隐藏的文件，文件都不在原路径了，索引里那条旧记录必须剔掉 */
    private fun dropRealHidden(list: List<MediaItem>): List<MediaItem> {
        val paths = RealVault.paths(app)
        if (paths.isEmpty()) return list
        val out = ArrayList<MediaItem>(list.size)
        for (m in list) if (originKeyOf(m) !in paths) out.add(m)
        return out
    }

    /** 两个都按时间降序的列表合并，O(n+m)：补几百条时不必把几万条整表重排 */
    private fun mergeSorted(a: List<MediaItem>, b: List<MediaItem>): List<MediaItem> {
        if (b.isEmpty()) return a
        if (a.isEmpty()) return b
        val out = ArrayList<MediaItem>(a.size + b.size)
        var i = 0
        var j = 0
        while (i < a.size && j < b.size) {
            if (a[i].sortTime >= b[j].sortTime) out.add(a[i++]) else out.add(b[j++])
        }
        while (i < a.size) out.add(a[i++])
        while (j < b.size) out.add(b[j++])
        return out
    }

    private fun rebuildIndex() {
        pathRootCache = null
        diskOnlyCache = null
        realIdCache = null
        byId.clear()
        var stamp = 1125899906842597L
        for (m in items) {
            byId[m.id] = m
            // 「内容指纹」：刷新一遍之后内容没变，就不用把几 MB 的索引重写一遍。
            // 宽高与来源（file:// / content://）也要算进去——它们决定下次启动时
            // 这张图能不能读出缩略图、会不会被当成坏图藏起来。
            stamp = stamp * 31 + m.id
            stamp = stamp * 31 + m.sortTime
            stamp = stamp * 31 + m.size
            stamp = stamp * 31 + m.width
            stamp = stamp * 31 + m.height
            stamp = stamp * 31 + (if (m.uri.scheme == "file") 1 else 0)
        }
        indexStamp = stamp
        /**
         * 这里**不能**再「把找不到的 id 从相册里删掉」。
         *
         * 以前这里做的是 `album.mediaIds.removeAll { !byId.containsKey(it) }`，
         * 本意是清理用户手动删掉的文件。但只要媒体暂时不在列表里——比如 .nomedia
         * 把这些条目从媒体库摘掉、或者扫描还没跑完——引用就会被**永久删除**，
         * 而且每次刷新都会再删一轮。真实后果就是：私密文件夹里 42 个相册，
         * 关一次隐藏变成 14 个、开一次变成 35 个，用户看起来就是文件丢了。
         *
         * 现在一条引用都不会因为「暂时看不见」而被删：
         * - 用户主动删除文件时，删除流程自己会把引用摘掉；
         * - 文件换了 id 的话，[IdLedger] 那边会把引用迁到新 id。
         */
        invalidateVaultCaches()
    }

    /** 当前索引的内容指纹（见 [rebuildIndex]） */
    @Volatile
    private var indexStamp = 0L

    /** 上次落盘时的指纹；一样就说明内容没变 */
    @Volatile
    private var savedStamp = Long.MIN_VALUE

    /**
     * 只在内容真的变了时才写索引文件。
     *
     * 索引是几 MB 的 JSON：每次刷新都重写一遍，等于每秒造出上万个字符串对象，
     * 一路把堆推到 GC 边缘，主线程就被拖得一顿一顿的。
     * 内容没变（绝大多数刷新都是这样）时这里什么都不做。
     */
    private fun persistIndexIfChanged(list: List<MediaItem>, sig: Long = -1L) {
        if (indexStamp == savedStamp) return
        val stamp = indexStamp
        runCatching { LumaStore.saveIndexBin(app, list, sig) }
        savedStamp = stamp
    }

    /** 本地数据被就地改过（删除媒体等），下次刷新必须重写一次索引 */
    fun markIndexDirty() {
        savedStamp = Long.MIN_VALUE
    }

    private fun rebuildMembership() {
        membership.clear()
        for (album in userAlbums) {
            for (mid in album.mediaIds) membership.getOrPut(mid) { LinkedHashSet() }.add(album.id)
        }
    }

    private fun scanMediaStore(): List<MediaItem> {
        if (!hasMediaPermission(app)) return emptyList()
        val list = ArrayList<MediaItem>(1024)
        list.addAll(query(isVideo = false))
        list.addAll(query(isVideo = true))
        list.sortByDescending { it.sortTime }
        return list
    }

    private fun query(isVideo: Boolean): List<MediaItem> {
        val baseUri = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val cols = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.BUCKET_ID,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
            MediaStore.MediaColumns.MIME_TYPE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            cols.add(MediaStore.MediaColumns.RELATIVE_PATH)
        }
        if (!isVideo) cols.add(MediaStore.Images.Media.DATE_TAKEN)
        else cols.add(MediaStore.Video.Media.DURATION)

        val selection = StringBuilder()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            selection.append("${MediaStore.MediaColumns.IS_PENDING}=0 AND ${MediaStore.MediaColumns.SIZE}>0")
        } else {
            selection.append("${MediaStore.MediaColumns.SIZE}>0")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            selection.append(" AND ${MediaStore.MediaColumns.IS_TRASHED}=0")
        }

        val out = ArrayList<MediaItem>(512)
        try {
            app.contentResolver.query(
                baseUri, cols.toTypedArray(), selection.toString(), null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val iName = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val iBid = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_ID)
                val iBname = c.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                val iAdded = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val iMod = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                val iSize = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val iW = c.getColumnIndexOrThrow(MediaStore.MediaColumns.WIDTH)
                val iH = c.getColumnIndexOrThrow(MediaStore.MediaColumns.HEIGHT)
                val iMime = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val iPath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH) else -1
                val iTaken = if (!isVideo) c.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN) else -1
                val iDur = if (isVideo) c.getColumnIndex(MediaStore.Video.Media.DURATION) else -1

                while (c.moveToNext()) {
                    val id = c.getLong(iId)
                    val added = (if (c.isNull(iAdded)) 0L else c.getLong(iAdded)) * 1000L
                    val taken = if (iTaken >= 0 && !c.isNull(iTaken)) c.getLong(iTaken) else 0L
                    val dur = if (iDur >= 0 && !c.isNull(iDur)) c.getLong(iDur) else 0L
                    val path = if (iPath >= 0) (c.getString(iPath) ?: "") else ""
                    val folder = path.trimEnd('/').substringAfterLast('/')
                    val bucketName = when {
                        iBname >= 0 && !c.isNull(iBname) -> c.getString(iBname) ?: "相机"
                        folder.isNotBlank() -> folder
                        else -> "相机"
                    }
                    val bucketId = if (iBid >= 0 && !c.isNull(iBid)) c.getLong(iBid)
                    else bucketName.hashCode().toLong()
                    out.add(
                        MediaItem(
                            id = id,
                            uri = ContentUris.withAppendedId(baseUri, id),
                            isVideo = isVideo,
                            bucketId = bucketId,
                            bucketName = bucketName.ifBlank { "相机" },
                            name = c.getString(iName) ?: "未知",
                            dateTaken = taken,
                            dateAdded = added,
                            dateModified = (if (c.isNull(iMod)) 0L else c.getLong(iMod)) * 1000L,
                            size = if (c.isNull(iSize)) 0L else c.getLong(iSize),
                            width = if (iW >= 0 && !c.isNull(iW)) c.getInt(iW) else 0,
                            height = if (iH >= 0 && !c.isNull(iH)) c.getInt(iH) else 0,
                            duration = dur,
                            mime = c.getString(iMime) ?: if (isVideo) "video/mp4" else "image/jpeg",
                            path = path
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    // ---------------- 相册操作（只建立引用，绝不复制文件） ----------------

    fun albumIdsOf(mediaId: Long): Set<Long> = membership[mediaId] ?: emptySet()

    fun createAlbum(name: String, mediaIds: Collection<Long> = emptyList(), folderId: Long = 0L): Long {
        val id = System.currentTimeMillis()
        val album = UserAlbum(id, name, mediaIds.firstOrNull() ?: 0L, id, folderId = folderId)
        album.mediaIds.addAll(mediaIds)
        userAlbums.add(album)
        persistAlbums()
        return id
    }

    fun addToAlbum(albumId: Long, ids: Collection<Long>) {
        val album = userAlbums.firstOrNull { it.id == albumId } ?: return
        album.mediaIds.addAll(ids)
        if (album.coverId == 0L) album.coverId = ids.firstOrNull() ?: 0L
        persistAlbums()
    }

    fun removeFromAlbum(albumId: Long, ids: Collection<Long>) {
        val album = userAlbums.firstOrNull { it.id == albumId } ?: return
        album.mediaIds.removeAll(ids)
        persistAlbums()
    }

    fun toggleAlbum(albumId: Long, mediaId: Long, add: Boolean) {
        if (add) addToAlbum(albumId, listOf(mediaId)) else removeFromAlbum(albumId, listOf(mediaId))
    }

    fun renameAlbum(albumId: Long, name: String) {
        val album = userAlbums.firstOrNull { it.id == albumId } ?: return
        album.name = name
        persistAlbums()
    }

    fun deleteAlbum(albumId: Long) {
        userAlbums.removeAll { it.id == albumId }
        persistAlbums()
    }

    private fun persistAlbums() {
        // 批量操作里先记账，等整批做完再落一次盘
        if (batchDepth > 0) {
            batchPersist = true
            return
        }
        rebuildMembership()
        invalidateVaultCaches()
        val albumSnapshot = userAlbums.map { album ->
            UserAlbum(
                album.id, album.name, album.coverId, album.createdAt,
                LinkedHashSet(album.mediaIds), album.folderId
            )
        }
        val folderSnapshot = folders.map {
            AlbumFolder(it.id, it.name, it.parentId, it.createdAt, it.sourcePath)
        }
        val bucketSnapshot = bucketTags.values
            .filter {
                it.folderId != 0L || it.alias.isNotBlank() || it.coverId != 0L ||
                    it.extraIds.isNotEmpty()
            }
            // 三个字段都不能丢：
            // · lastKnownName —— .nomedia 藏起目录后扫描读不到文件，下次启动只剩这条
            //   记录，名字丢了就变成一堆「未命名 · 0 项」的空相册；
            // · extraIds —— 「添加到相册」补进来的成员，丢了就等于用户加的图凭空消失；
            // · folderId / alias / coverId —— 归属、改名、封面。
            .map {
                BucketTag(
                    it.key, it.folderId, it.alias, it.coverId, it.lastKnownName,
                    LinkedHashSet(it.extraIds)
                )
            }
        ioExecutor.execute {
            LumaStore.saveAlbums(app, albumSnapshot)
            LumaStore.saveFolders(app, folderSnapshot)
            LumaStore.saveBucketTags(app, bucketSnapshot)
        }
        notifyChanged()
    }

    fun onMediaDeleted(ids: Collection<Long>) {
        val idSet = ids.toHashSet()
        items = items.filterNot { idSet.contains(it.id) }
        idSet.forEach { byId.remove(it) }
        for (album in userAlbums) {
            album.mediaIds.removeAll(idSet)
            if (idSet.contains(album.coverId)) album.coverId = 0L
        }
        // 删除真文件之后，私密里的引用也要一起清掉：否则私密窗口一直挂着
        // 一个点开就是空白的 id，计数也永远对不上
        val vaultBefore = vault.mediaIds.size + vault.decoyMediaIds.size + vault.mediaFolder.size
        vault.mediaIds.removeAll(idSet)
        vault.decoyMediaIds.removeAll(idSet)
        idSet.forEach { vault.mediaFolder.remove(it) }
        if (vault.mediaIds.size + vault.decoyMediaIds.size + vault.mediaFolder.size != vaultBefore) {
            VaultStore.save(app, vault)
            invalidateVaultCaches()
        }
        val snapshot = items
        markIndexDirty()
        ioExecutor.execute { LumaStore.saveIndex(app, snapshot) }
        persistAlbums()
    }
}

fun hasMediaPermission(ctx: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }
}

fun mediaPermissions(): Array<String> {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    } else {
        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
}

fun Uri.mediaUri(): Uri = this
