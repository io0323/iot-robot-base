package com.io.iot.robot.base.data.local

import com.io.iot.robot.base.data.remote.toByteArray
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanFalse
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.dataUsingEncoding
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleWhenUnlockedThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecAttrSynchronizable
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecReturnData
import platform.Security.kSecValueData

/** Keychain の読み書き。失敗したら、番号だけを持つ例外を投げる。 */
interface Keychain {
    /** なければ null。 */
    fun read(name: String): String?

    fun write(
        name: String,
        value: String,
    )

    /** なくてもよい。 */
    fun delete(name: String)

    /** このアプリが置いたものを、すべて消す。 */
    fun deleteAll()
}

class KeychainException(
    status: Int,
) : Exception("keychain status $status")

/** この端末だけに置き、ロックを解いている間だけ読めるようにする。 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class SystemKeychain(
    private val service: String = "com.io.iot.robot.base.token",
) : Keychain {
    override fun read(name: String): String? =
        memScoped {
            val found = alloc<CFTypeRefVar>()
            val status =
                query(name) {
                    add(kSecReturnData, kCFBooleanTrue)
                    SecItemCopyMatching(this, found.ptr)
                }
            if (status == errSecItemNotFound) {
                return null
            }
            check(status)
            (CFBridgingRelease(found.value) as NSData).toByteArray().decodeToString()
        }

    override fun write(
        name: String,
        value: String,
    ) {
        // 前の値を書き換えると、前の条件が残りうる。消してから、今の条件で作る
        delete(name)
        val data = CFBridgingRetain((value as NSString).dataUsingEncoding(NSUTF8StringEncoding))
        try {
            check(
                query(name) {
                    add(kSecValueData, data)
                    add(kSecAttrAccessible, kSecAttrAccessibleWhenUnlockedThisDeviceOnly)
                    SecItemAdd(this, null)
                },
            )
        } finally {
            CFRelease(data)
        }
    }

    override fun delete(name: String) = checkDeleted(query(name) { SecItemDelete(this) })

    override fun deleteAll() = checkDeleted(query(null) { SecItemDelete(this) })

    private fun query(
        name: String?,
        use: CFMutableDictionaryRef.() -> Int,
    ): Int {
        val dictionary =
            checkNotNull(
                CFDictionaryCreateMutable(
                    null,
                    0,
                    kCFTypeDictionaryKeyCallBacks.ptr,
                    kCFTypeDictionaryValueCallBacks.ptr,
                ),
            )
        val owned = listOfNotNull(service, name).map { CFBridgingRetain(it) }
        try {
            dictionary.add(kSecClass, kSecClassGenericPassword)
            dictionary.add(kSecAttrSynchronizable, kCFBooleanFalse)
            dictionary.add(kSecAttrService, owned.first())
            if (name != null) {
                dictionary.add(kSecAttrAccount, owned.last())
            }
            return dictionary.use()
        } finally {
            owned.forEach(::CFRelease)
            CFRelease(dictionary)
        }
    }

    private fun CFMutableDictionaryRef.add(
        key: CFStringRef?,
        value: CFTypeRef?,
    ) = CFDictionaryAddValue(this, key, value)

    private fun check(status: Int) {
        if (status != errSecSuccess) {
            throw KeychainException(status)
        }
    }

    private fun checkDeleted(status: Int) {
        if (status != errSecItemNotFound) {
            check(status)
        }
    }
}
