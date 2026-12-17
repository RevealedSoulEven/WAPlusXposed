package com.souleven.wap

import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import org.json.JSONArray
import org.json.JSONObject
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.enums.UsingType
import org.luckypray.dexkit.query.matchers.FieldMatcher
import java.io.File

object CacheManager {

    private fun getCacheFile(packageName: String): File {
        return File("/data/data/$packageName/files/wap.cache")
    }

    fun scan(lpparam: LoadPackageParam, waVersion: Long): Cache {
        val apkPath = lpparam.appInfo.sourceDir
        val loader = lpparam.classLoader
        DexKitBridge.create(apkPath).use { bridge ->
            val enumCandidates = bridge.findClass {
                matcher {
                    modifiers = 0x4000
                    usingStrings("APP_THEMES", "APP_ICONS", "STICKERS")
                }
            }

            val enumMatches = enumCandidates.mapNotNull { candidate ->
                val candidateName = candidate.name
                val methods = bridge.findMethod {
                    matcher {
                        returnType = "boolean"
                        paramTypes(candidateName)

                        addUsingField(
                            FieldMatcher()
                                .name("retainedUntilAppRestart")
                                .type("boolean"),
                            UsingType.Read
                        )
                    }
                }

                val exactMatches = methods.mapNotNull exactMatch@{ methodData ->
                    val clazz = methodData.declaredClass?.getInstance(loader)
                            ?: return@exactMatch null
                    val methodName = methodData.name

                    val reflected = clazz.declaredMethods.firstOrNull { method ->
                        method.name == methodName &&
                                method.returnType == Boolean::class.javaPrimitiveType &&
                                method.parameterTypes.size == 1 &&
                                method.parameterTypes[0].name == candidateName
                    } ?: return@exactMatch null

                    XposedBridge.log("WAP: Exact match ${clazz.name}.${reflected.name}")
                    CachedClass(clazz.name, listOf(reflected.name))
                }

                if (exactMatches.isEmpty()) null else candidate to exactMatches
            }

            if (enumMatches.size != 1) {
                val candidateNames = enumCandidates.joinToString { it.name }
                XposedBridge.log(
                    "WAP: expected 1 enum with an exact target method; " +
                            "found ${enumMatches.size} among ${enumCandidates.size} string matches: $candidateNames"
                )
                throw IllegalStateException("Ambiguous enum matcher")
            }

            val (enumClass, classes) = enumMatches.single()

            val enumName = enumClass.name
            XposedBridge.log("WAP: Enum = $enumName")

            return Cache(
                waVersion = waVersion,
                moduleVersion = BuildConfig.VERSION_CODE,
                enumClass = enumName,
                classes = classes
            )
        }
    }

    fun loadCache(packageName: String): Cache? {
        try {
            val file = getCacheFile(packageName)
            if (!file.exists()) {
                XposedBridge.log("WAP: Cache doesn't exist for $packageName")
                return null
            }

            val json = JSONObject(file.readText())
            val classes = mutableListOf<CachedClass>()
            val arr = json.getJSONArray("classes")

            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val methods = mutableListOf<String>()
                val methodArray = obj.getJSONArray("methods")

                for (j in 0 until methodArray.length()) {
                    methods += methodArray.getString(j)
                }
                classes += CachedClass(obj.getString("name"), methods)
            }

            return Cache(
                waVersion = json.getLong("waVersion"),
                moduleVersion = json.getInt("moduleVersion"),
                enumClass = json.getString("enumClass"),
                classes = classes
            )
        } catch (t: Throwable) {
            XposedBridge.log("WAP: " + t.stackTraceToString())
            return null
        }
    }

    fun saveCache(packageName: String, cache: Cache) {
        try {
            val file = getCacheFile(packageName)
            file.parentFile?.mkdirs()
            val root = JSONObject()
            root.put("waVersion", cache.waVersion)
            root.put("moduleVersion", cache.moduleVersion)
            root.put("enumClass", cache.enumClass)

            val classArray = JSONArray()
            cache.classes.forEach { clazz ->
                val obj = JSONObject()
                obj.put("name", clazz.name)
                val methods = JSONArray()
                clazz.methods.forEach { methods.put(it) }
                obj.put("methods", methods)
                classArray.put(obj)
            }
            root.put("classes", classArray)

            file.writeText(root.toString())
            XposedBridge.log("WAP: Cache saved for $packageName")
        } catch (t: Throwable) {
            XposedBridge.log("WAP: " + t.stackTraceToString())
        }
    }

    fun deleteCache(packageName: String) {
        try {
            getCacheFile(packageName).delete()
            XposedBridge.log("WAP: Cache deleted for $packageName")
        } catch (t: Throwable) {
            XposedBridge.log("WAP: " + t.stackTraceToString())
        }
    }

    fun getWhatsAppVersion(lpparam: LoadPackageParam): Long {
        return try {
            val parserCls = XposedHelpers.findClass("android.content.pm.PackageParser", lpparam.classLoader)
            val parser = parserCls.getDeclaredConstructor().newInstance()
            val apkFile = File(lpparam.appInfo.sourceDir)
            val pkg = XposedHelpers.callMethod(parser, "parsePackage", apkFile, 0)

            try {
                XposedHelpers.getLongField(pkg, "mLongVersionCode")
            } catch (_: Throwable) {
                XposedHelpers.getIntField(pkg, "mVersionCode").toLong()
            }
        } catch (t: Throwable) {
            XposedBridge.log("WAP: " + "Failed to parse version code: ${t.message}")
            0L
        }
    }
}

data class Cache(
    val waVersion: Long,
    val moduleVersion: Int,
    val enumClass: String,
    val classes: List<CachedClass>
)

data class CachedClass(
    val name: String,
    val methods: List<String>
)
