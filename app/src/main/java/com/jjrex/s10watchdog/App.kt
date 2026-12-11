package com.jjrex.s10watchdog

import android.app.Application
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.KadbCertPolicy
import com.flyfishxu.kadb.cert.OkioFilePrivateKeyStore
import okio.Path.Companion.toOkioPath
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.File
import java.security.KeyFactory
import java.security.Security

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        LogStore.init(this)
        installBouncyCastleFirst()
        try {
            KadbCert.configure(
                store = OkioFilePrivateKeyStore(
                    privateKeyPath = File(filesDir, "adb_private_key.pem").toOkioPath()
                ),
                policy = KadbCertPolicy(),
                additionalPrivateKeysPem = emptyList()
            )
            try {
                val snap = KadbCert.ensureReady()
                LogStore.log("app", "ADB身份自检通过 指纹=${snap.fingerprintSha256.take(12)}…")
            } catch (e: Exception) {
                LogStore.log("app", "ADB身份自检失败(${e.message})，轮换新密钥重试")
                val snap = KadbCert.rotate()
                LogStore.log("app", "已轮换ADB密钥 指纹=${snap.fingerprintSha256.take(12)}… 需重新配对")
            }
        } catch (e: Exception) {
            LogStore.log("app", "KadbCert 初始化失败: ${e.javaClass.simpleName}: ${e.message}")
        }
        LogStore.log("app", "应用启动 v0.1.8")
    }

    /**
     * Samsung Android 11's default RSA KeyFactory returns a private key that
     * does not implement RSAPrivateCrtKey, so Kadb cannot derive the public
     * key and pairing dies with PolicyViolation. The bundled BouncyCastle
     * provider parses PKCS#8 RSA keys into CRT keys, so put it first.
     * (bcprov has no JSSE, TLS still goes through Conscrypt.)
     */
    private fun installBouncyCastleFirst() {
        try {
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
            val pos = Security.insertProviderAt(BouncyCastleProvider(), 1)
            val kfProvider = KeyFactory.getInstance("RSA").provider.name
            LogStore.log("app", "BouncyCastle 已置首位(pos=$pos)，RSA KeyFactory 提供者=$kfProvider")
        } catch (e: Exception) {
            LogStore.log("app", "BouncyCastle 安装失败: ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
