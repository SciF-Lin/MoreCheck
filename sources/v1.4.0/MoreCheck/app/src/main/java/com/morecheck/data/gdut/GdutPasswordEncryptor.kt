package com.morecheck.data.gdut

import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 广工 CAS 密码加密（复刻学校登录页 `encrypt.js` 的 `encryptPassword`）。
 *
 * ## 为什么要加密（2026-12-24 实测确认）
 *
 * 广工统一认证页启用了 `pwdEncryptSalt`：明文密码 POST 一定失败，服务端会先按学校
 * 前端脚本的规则解密。实测 `authserver.gdut.edu.cn/authserver/login` 的加密逻辑为：
 * ```
 * encryptPassword(pwd, salt) = AES/CBC/PKCS7(
 *     plaintext = randomString(64) + pwd,
 *     key = salt(UTF-8),           // 每次 GET 登录页动态下发的 pwdEncryptSalt
 *     iv  = randomString(16)(UTF-8)
 * ) -> Base64
 * ```
 * 其中 `randomString` 的字符集是 `$aes_chars`。用假账号按此格式 POST，服务端返回
 * 「该账号非常用账号或用户名密码有误」——即**正确解密并完成了账号校验**，证明加密与
 * 表单字段组合完全符合学校预期。
 *
 * ## 凭什么零新增依赖
 *
 * Java/Android 自带 `javax.crypto` 的 AES/CBC/PKCS5Padding（与 CryptoJS 的
 * Pkcs7 等价），Base64 也是 JDK 自带。因此不需要引入 CryptoJS 或任何三方库。
 *
 * ## 纯逻辑
 *
 * 不引用任何 `android.*`，可在 `src/test` 里直接 JVM 单测（可逆性 / 随机性 / 前缀长度）。
 */
object GdutPasswordEncryptor {

    /** 与学校 `encrypt.js` 的 `$aes_chars` 逐字一致。 */
    private const val AES_CHARS = "ABCDEFGHJKMNPQRSTWXYZabcdefhijkmnprstwxyz2345678"
    private const val PREFIX_LEN = 64
    private const val IV_LEN = 16

    private val secureRandom = SecureRandom()

    /**
     * 把明文密码加密成可直接放进 `password` 字段的密文。
     *
     * @param password 用户输入的明文密码。
     * @param salt 本次登录页的 `pwdEncryptSalt`（动态，每次 GET 都不同）。
     * @return Base64 密文；[salt] 为空时按学校脚本行为原样返回明文。
     */
    fun encrypt(password: String, salt: String): String {
        if (salt.isEmpty()) return password
        val clear = randomString(PREFIX_LEN) + password
        val iv = randomString(IV_LEN)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(salt.trim().toByteArray(StandardCharsets.UTF_8), "AES"),
            IvParameterSpec(iv.toByteArray(StandardCharsets.UTF_8))
        )
        return Base64.getEncoder().encodeToString(
            cipher.doFinal(clear.toByteArray(StandardCharsets.UTF_8))
        )
    }

    /** 生成学校字符集内的随机串。 */
    private fun randomString(length: Int): String {
        val sb = StringBuilder(length)
        repeat(length) { sb.append(AES_CHARS[secureRandom.nextInt(AES_CHARS.length)]) }
        return sb.toString()
    }
}
