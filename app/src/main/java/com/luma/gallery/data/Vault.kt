package com.luma.gallery.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

/** 真正的私密文件夹（负值 id，永远不会和按时间戳生成的文件夹撞号） */
const val VAULT_FOLDER_ID = -9527L

/** 诱饵密码打开的「假私密文件夹」，内容与真身完全隔离 */
const val VAULT_DECOY_FOLDER_ID = -9528L

/** 私密文件夹里「单独放进去的照片/视频」用一个虚拟相册来承载 */
const val VAULT_MEDIA_KEY = "vault:media"
const val VAULT_DECOY_MEDIA_KEY = "vault:decoy"
const val VAULT_MEDIA_NAME = "私密文件"

const val VAULT_NAME = "私密文件夹"

fun isVaultFolder(id: Long): Boolean = id == VAULT_FOLDER_ID || id == VAULT_DECOY_FOLDER_ID

fun isVaultMediaKey(key: String): Boolean = key == VAULT_MEDIA_KEY || key == VAULT_DECOY_MEDIA_KEY

fun vaultMediaKeyOf(folderId: Long): String =
    if (folderId == VAULT_DECOY_FOLDER_ID) VAULT_DECOY_MEDIA_KEY else VAULT_MEDIA_KEY

/** 解锁结果：真实私密文件夹 / 诱饵 / 密码不对 */
enum class VaultUnlock { NONE, REAL, DECOY }

/**
 * 私密文件夹的状态：
 * - salt/hash：数字密码（多次 SHA-256 迭代，绝不明文保存，也不上传任何服务器）
 * - decoySalt/decoyHash：诱饵密码，打开的是一个独立的空沙箱
 * - biometric：是否允许指纹快速解锁（只解锁真身）
 * - mediaIds / decoyMediaIds：两种模式下单独放进去的照片与视频，互不可见
 * - mediaFolder：每一张「单独放进去」的媒体属于私密里的哪个子文件夹。
 *   没有记录时按私密根目录算（兼容旧数据）。
 *
 * 私密相册（系统相册或自建相册）不复制文件，只是把 folderId 指向
 * [VAULT_FOLDER_ID]（或 [VAULT_DECOY_FOLDER_ID]），成员仍然实时算出来。
 */
class VaultState {
    var salt: String = ""
    var hash: String = ""
    var decoySalt: String = ""
    var decoyHash: String = ""
    var biometric: Boolean = false
    val mediaIds: MutableSet<Long> = LinkedHashSet()
    val decoyMediaIds: MutableSet<Long> = LinkedHashSet()
    /** 媒体 id → 它所在的那个私密子文件夹（私密根目录也会记一条） */
    val mediaFolder: MutableMap<Long, Long> = LinkedHashMap()

    val configured: Boolean get() = hash.isNotEmpty()
    val decoyConfigured: Boolean get() = decoyHash.isNotEmpty()

    fun mediaIdsOf(folderId: Long): MutableSet<Long> =
        if (folderId == VAULT_DECOY_FOLDER_ID) decoyMediaIds else mediaIds

    fun pinMatches(pin: String, salt: String, hash: String): Boolean =
        hash.isNotEmpty() && VaultStore.pinHash(pin, salt) == hash
}

object VaultStore {

    private const val FILE = "vault.json"

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    fun load(ctx: Context): VaultState {
        val state = VaultState()
        val f = file(ctx)
        if (!f.exists() || f.length() == 0L) return state
        return try {
            val o = JSONObject(f.readText())
            state.salt = o.optString("salt", "")
            state.hash = o.optString("hash", "")
            state.decoySalt = o.optString("dsalt", "")
            state.decoyHash = o.optString("dhash", "")
            state.biometric = o.optBoolean("bio", false)
            o.optJSONArray("ids")?.let { ids ->
                for (i in 0 until ids.length()) state.mediaIds.add(ids.getLong(i))
            }
            o.optJSONArray("dids")?.let { ids ->
                for (i in 0 until ids.length()) state.decoyMediaIds.add(ids.getLong(i))
            }
            o.optJSONObject("mf")?.let { mf ->
                val keys = mf.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val mid = k.toLongOrNull() ?: continue
                    state.mediaFolder[mid] = mf.optLong(k, 0L)
                }
            }
            state
        } catch (t: Throwable) {
            state
        }
    }

    fun save(ctx: Context, state: VaultState) {
        try {
            val o = JSONObject()
            o.put("salt", state.salt)
            o.put("hash", state.hash)
            o.put("dsalt", state.decoySalt)
            o.put("dhash", state.decoyHash)
            o.put("bio", state.biometric)
            val ids = JSONArray()
            for (id in state.mediaIds) ids.put(id)
            o.put("ids", ids)
            val dids = JSONArray()
            for (id in state.decoyMediaIds) dids.put(id)
            o.put("dids", dids)
            if (state.mediaFolder.isNotEmpty()) {
                val mf = JSONObject()
                for ((mid, fid) in state.mediaFolder) mf.put(mid.toString(), fid)
                o.put("mf", mf)
            }
            val f = file(ctx)
            val tmp = File(f.parentFile, "$FILE.tmp")
            tmp.writeText(o.toString())
            if (f.exists()) f.delete()
            tmp.renameTo(f)
        } catch (_: Throwable) {
        }
    }

    fun newSalt(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** 12,000 次 SHA-256，纯本地校验，肉眼等待时间可以忽略 */
    fun pinHash(pin: String, salt: String): String {
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            var data = (salt + ":" + pin).toByteArray(Charsets.UTF_8)
            repeat(12000) { data = md.digest(data) }
            data.joinToString("") { "%02x".format(it) }
        } catch (t: Throwable) {
            ""
        }
    }
}
