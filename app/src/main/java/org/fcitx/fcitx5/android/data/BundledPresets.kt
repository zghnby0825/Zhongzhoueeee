/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.config.UserConfigFiles
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber
import java.io.File

/**
 * 内置资源（键盘布局 / 主题 / 图标主题 / 弹出定义）安装器。
 *
 * 这些资源随 APK 打包在 `assets/bundled/` 下，首次启动时解包到应用外部
 * 文件目录的对应位置，实现"开箱即用"：
 *
 * - `bundled/keyboard_layouts/TextKeyboardLayout.<名称>.json` → `config/`，并注册对应 profile
 * - `bundled/keyboard_layouts/PopupPreset.json`               → 不落盘，作为运行时默认弹出定义
 * - `bundled/themes/<主题名>.json`                            → `theme/`（自定义主题目录）
 * - `bundled/icon_themes/<主题名>.json`                       → `icon_themes/`
 * - `bundled/fonts/<字体文件名>`                              → `fonts/`（「字体设定」读取的目录）
 *
 * 安装幂等且不覆盖用户修改：每个资源以"asset 路径 + 字节数"为版本标记记录在
 * SharedPreferences 中；默认不覆盖已存在的文件，显式登记更新的资源只在
 * 文件大小和已证上一版 SHA-256 均匹配时替换，保留用户自行修改的版本。
 * 登记更新还记录旧字节数，允许修正旧登记后重试仍存在的原版文件；更新资源须同步登记旧字节数。
 * 目标文件不存在时总是按原名重新写出：用户删除的内置资源会在下次安装时补回，
 * 版本标记只用于判断已存在的文件是否需要更新（见 [installAsset]）。
 */
object BundledPresets {

    private const val PREF_NAME = "bundled_presets"
    private const val KEY_INSTALLED = "installed"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val prefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    }

    /** 已处理版本及更新来源标记；用于判断已存在的文件是否需要更新，不阻止补回已删除的文件。 */
    private val handled: MutableSet<String> by lazy {
        prefs.getStringSet(KEY_INSTALLED, emptySet())?.toMutableSet() ?: mutableSetOf()
    }

    private fun mark(vararg tags: String) {
        handled.addAll(tags)
        prefs.edit { putStringSet(KEY_INSTALLED, handled) }
    }

    /** Android assets 无法可靠列举中文文件名，直接维护清单最可靠。 */
    private val layoutAssets = listOf(
        // 首项即新装设备默认布局：小鹤音形。
        "TextKeyboardLayout.小鹤音形.json",
        "TextKeyboardLayout.小鹤双拼.json",
        "TextKeyboardLayout.小鹤万象Pro.json"
    )

    /**
     * 「上一版内置内容」的字节大小，用于区分用户是否改过本地文件：
     * [installAsset] 以这里的登记值筛选，再核对已证原版 SHA-256 才原位替换，
     * 长度不同即视为用户自己编辑过、保留用户版本。
     *
     * 因此每次更新某个资源后，要把这里的值改成**更新前那一版的字节数**
     * （不是新版本的字节数），否则新内容对存量用户永不生效；未登记的
     * 资源则只在目标文件不存在时才写出。
     */
    private val assetSizes = mapOf(
        // 小鹤三套：登记上一版（自用版首发）字节数，用于把旧内容平滑换成新内容。
        "bundled/keyboard_layouts/TextKeyboardLayout.小鹤双拼.json" to setOf(2224, 2250),
        "bundled/keyboard_layouts/TextKeyboardLayout.小鹤万象Pro.json" to setOf(2561, 2594),
        "bundled/keyboard_layouts/TextKeyboardLayout.小鹤音形.json" to setOf(2565, 2598),
        // 上游内置布局（自用版只保留小鹤三套，以下登记仅用于退役清理旧文件）。
        "bundled/keyboard_layouts/TextKeyboardLayout.QM-朝花.json" to setOf(75300, 75292),
        "bundled/keyboard_layouts/TextKeyboardLayout.大同-9+18+26keys.json" to setOf(13777, 18824),
        "bundled/keyboard_layouts/TextKeyboardLayout.九键布局.json" to setOf(15475),
        "bundled/keyboard_layouts/TextKeyboardLayout.行之-26键.json" to setOf(69493),
        "bundled/keyboard_layouts/TextKeyboardLayout.行之-万象九键v2.json" to setOf(34878),
        "bundled/keyboard_layouts/TextKeyboardLayout.Sandy-数字行26+万象九键.json" to setOf(36265, 49718),
        "bundled/keyboard_layouts/TextKeyboardLayout.水彩.json" to setOf(30782, 29432, 34547, 35444, 35426),
        "bundled/keyboard_layouts/TextKeyboardLayout.普蓝.json" to setOf(9436, 9902, 13424, 13406),
        "bundled/icon_themes/谷歌.json" to setOf(68073),
        // 成套主题：保留既有登记、HEAD 资源及本轮已安装旧包的字节数。
        "bundled/icon_themes/水彩.json" to setOf(183743, 188289, 262232, 264678, 269247, 266801, 273016),
        "bundled/themes/水彩.json" to setOf(838),
        "bundled/icon_themes/普蓝.json" to setOf(62181, 83553, 105328, 102311),
        "bundled/themes/普蓝.json" to setOf(701),
        "bundled/icon_themes/无题.json" to setOf(14531),
        "bundled/icon_themes/长日将烬.json" to setOf(59752),
        "bundled/fonts/字体图标.otf" to setOf(9020)
    )

    /**
     * 已退役的内置资源：只有字节数和已证原版 SHA-256 均匹配才删除。
     *
     * 主题改名会留下旧文件名的那一份，它与新文件同名不同名地并存，主题列表里就会出现
     * 两张几乎一样的卡片。内容摘要未知或用户改过的文件保留，与 [installAsset] 的判定一致。
     */
    // Exact raw Git blob bytes from ancestors of 393f5b593db682091a52101df46dd68b096b0afc.
    // Unproven historical sizes or APK line-ending variants are deliberately preserved.
    private val originalAssetDigests = mapOf(
        // 小鹤三套：自用版首发那一版的摘要，匹配才说明用户没改过、可以换成新内容。
        "bundled/keyboard_layouts/TextKeyboardLayout.小鹤双拼.json" to setOf(
            "1c08a41ca1fc2666f5a548ac4613b7be1d593b2f3735deea971463484a31a996",
            "a8e0e27bfebb0ea31ce7c431a2bffded4b8907f5661ed17a0de84e24734237e3"
        ),
        "bundled/keyboard_layouts/TextKeyboardLayout.小鹤万象Pro.json" to setOf(
            "d4f1f62a4f1f0ef55883efad414598f5e6d1956a264377e68afc0e9270e181f2",
            "f52a8eaee67e7c8791e24f790f6a817ff32faff8353116276ac136d5070678d3"
        ),
        "bundled/keyboard_layouts/TextKeyboardLayout.小鹤音形.json" to setOf(
            "e4918855f826e8e8f1bf4f1a506afbffa1b1d523ac898dc68238b9a3042692e3",
            "c2027721f7e36bfe6a28d6d4c33122957d48f52c4a0cdac73929ffe94e737cb5"
        ),
        "bundled/keyboard_layouts/TextKeyboardLayout.QM-朝花.json" to setOf(
            "8f2cad4cd902de675a70f972481d7b612cb7bdeeadfc1e1180132ad29ca1f2c8",
            "f96ba52f485c50d94344256020d47d65acc4986a6ea83d603384707ba4e0f6c8"
        ),
        "bundled/keyboard_layouts/TextKeyboardLayout.大同-9+18+26keys.json" to setOf(
            "af642b985a0acbe54de58af7c5a280c5572a5faaf31422af4bb5e139e54b8c39",
            "59e60b0d50a3f09e042eeffe72b0fc74cb1ef3944667abf6f5cb77a300b87608"
        ),
        "bundled/keyboard_layouts/TextKeyboardLayout.九键布局.json" to setOf(
            "c2374f2ee2c9c356ec74f7cbf0d29cb77038ee08ccdd26db43ea3cabc2082a04"
        ),
        "bundled/keyboard_layouts/TextKeyboardLayout.行之-26键.json" to setOf(
            "964ef07b9829eefefb4518463e9ef3ec14e2eeef01308fcce16f35b36773e044"
        ),
        "bundled/keyboard_layouts/TextKeyboardLayout.行之-万象九键v2.json" to setOf(
            "ee3fcb2f76da6d110dcbf0d86f18a1a48e8975f16f12b02b62bf9f1f2a871805"
        ),
        "bundled/themes/普蓝.json" to setOf("cf9d28619794404226afa5e8439cca27b34c7040a62533eb00ab6762bc9a13db"),
        "bundled/fonts/字体图标.otf" to setOf("613c6c34aeb93b6d2ab2ff9f35fec27a6a94d8cca05908de9b253c6eeb99776b"),
        "bundled/icon_themes/普蓝.json" to setOf(
            "b60f8c2d757abc4c46acff75b69cc35dc962c7d04d6b2556250ed1588e66af8b",
            "6415c4fa8ba382600508b23f34c0a147c411e3f1a9235dab3298487f5c4c3ecf"
        ),
        "bundled/icon_themes/水彩.json" to setOf(
            "deb78e0e0df46e6198352d0fa3fbf316e37dbda7d7423d56191d64ab2f121733",
            "dfcf4977d931834089aff9c2de2fc6e9704bf1b060cf4cfa482bb4dfb1af6ab9"
        ),
        "bundled/icon_themes/无题.json" to setOf(
            "310b450cb8e40f4172ae9f326103cd5504c6da1fcfde8c23d9ed022fa5fcd896"
        ),
        "bundled/icon_themes/长日将烬.json" to setOf(
            "866d3520939e87c4954d72f4735f55169745b0a456b231853ee4aaeecdfff7d0"
        ),
        "bundled/keyboard_layouts/TextKeyboardLayout.普蓝.json" to setOf(
            "d0ca164a1f9e797026b0fb11b7bc90c2189be50ccde05d8853373778c6f69a48",
            "fb6ebe556c8c2af1cc4e3dfa89f4d572fe8ccbb2e4e9bd9d7aa2fd815f206865"
        ),
        "bundled/keyboard_layouts/TextKeyboardLayout.水彩.json" to setOf(
            "f3133c7393aee97e4febdfee6bb9f9d86734c74b4708e17e320c26f619fdcd97",
            "e489a451b6958287270148ed46b094f72c1020fc74f20aaca2f9b7951b1fe330"
        ),
        "bundled/icon_themes/谷歌.json" to setOf("1428a57ea4d63793f0331ead33ca36a48346333321e1a4dc07616b838e671cb6"),
        "bundled/keyboard_layouts/TextKeyboardLayout.Sandy-数字行26+万象九键.json" to setOf(
            "5dec5c1571763dacf49bb0b5096cde4550ec1efe1c898e2c284da9377f38290b",
            "b633f927ee08d26e4021506c0f65e8579edbdb2ed0dd788b784ebb955d9fd4d3"
        )
    )

    private val retiredAssets = mapOf(
        "theme/水彩（浅色）.json" to 850L,
        "icon_themes/蓝狐狸.json" to 56240L,
        "config/TextKeyboardLayout.蓝狐狸.json" to 19729L,
        "theme/蓝狐狸.json" to 709L,
        // 自用版只内置小鹤三套布局与「谷歌」图标主题，上游其余内置项退役。
        "config/TextKeyboardLayout.大同-9+18+26keys.json" to 18824L,
        "config/TextKeyboardLayout.九键布局.json" to 15475L,
        "config/TextKeyboardLayout.行之-26键.json" to 69493L,
        "config/TextKeyboardLayout.行之-万象九键v2.json" to 34878L,
        "config/TextKeyboardLayout.QM-朝花.json" to 75292L,
        "config/TextKeyboardLayout.Sandy-数字行26+万象九键.json" to 49718L,
        "config/TextKeyboardLayout.水彩.json" to 35426L,
        "config/TextKeyboardLayout.普蓝.json" to 13406L,
        "icon_themes/无题.json" to 14531L,
        "icon_themes/长日将烬.json" to 59752L,
        "icon_themes/水彩.json" to 273016L,
        "icon_themes/普蓝.json" to 102311L
    )

    private val themeAssets = listOf(
        "森林集·write.json",
        "长日将烬.json",
        "braun-minimal-dark.json",
        "braun-minimal-light.json",
        "Caramel Dawn.json",
        "Caramel Ember.json",
        "github-dark-dim.json",
        "industrial-orange-light.json",
        "isGboard.json",
        "sage-journey.json",
        "WeChat Dark.json",
        "wechat-light.json",
        "水彩.json",
        "普蓝.json"
    )

    /**
     * 图标主题：自用版只保留「谷歌」，其余上游图标主题退役。
     */
    private val iconThemeAssets = listOf(
        "谷歌.json"
    )

    /**
     * 内置字体：安装到 `fonts/`，即「字体设定」列出可选字体的目录。
     * 成套主题引用的字体必须在这里登记，否则新装设备上主题会指向一个不存在的文件。
     */
    private val fontAssets = listOf(
        "字体图标.otf"
    )

    const val POPUP_PRESET_ASSET = "bundled/keyboard_layouts/PopupPreset.json"

    /** 布局文件名 → profile 名（去掉 TextKeyboardLayout. 前缀与 .json 后缀）。 */
    fun layoutProfileOf(fileName: String): String? {
        if (!fileName.startsWith("TextKeyboardLayout.") || !fileName.endsWith(".json")) return null
        return fileName.removePrefix("TextKeyboardLayout.").removeSuffix(".json")
    }

    /**
     * 在后台安装内置资源。重复调用是安全的；安装失败只记录日志，不影响启动。
     * [onComplete] 在本次安装尝试结束后于后台线程调用。
     */
    fun installAsync(onComplete: () -> Unit = {}) {
        scope.launch {
            runCatching { install() }.onFailure {
                Timber.w(it, "Failed to install bundled presets")
            }
            onComplete()
        }
    }

    private fun install() {
        val extDir = appContext.getExternalFilesDir(null) ?: return
        var installedCount = 0

        // 键盘布局：安装到 config/
        val configDir = UserConfigFiles.configDir() ?: File(extDir, "config").apply { mkdirs() }
        // 只有第一次铺内置布局时才自动选中第一套；之后用户显式选择 "default" 也要保留，
        // 不能因为每次启动都跑一遍而把他改回内置布局。
        val hadBundledLayout = layoutAssets.any { File(configDir, it).isFile }
        layoutAssets.forEach { name ->
            installAsset("bundled/keyboard_layouts/$name", File(configDir, name)).let { installedCount += it }
        }

        // 退役资源：只删除仍与上一版内置内容一致的文件，用户改过的保留。
        // 必须排在下面的改名迁移之前：迁移是否安全取决于旧文件是否还在——
        // 原版旧文件删掉才迁移选择，用户改过而留下的旧文件则保留其选择。
        retiredAssets.forEach { (path, size) ->
            val file = File(extDir, path)
            val assetPath = when {
                path.startsWith("theme/") -> "bundled/themes/" + path.removePrefix("theme/")
                path.startsWith("config/") -> "bundled/keyboard_layouts/" + path.removePrefix("config/")
                else -> "bundled/$path"
            }
            if (knownOriginalDigest(assetPath, file, setOf(size.toInt())) != null) {
                if (file.delete()) {
                    Timber.i("Retired bundled asset %s", path)
                    installedCount += 1
                }
            }
        }

        // 改名迁移必须每次跑；首次默认布局的选择只在还没有任何内置布局时做。
        ensureLayoutProfile(allowDefaultProfileSelection = !hadBundledLayout)

        // 主题：安装到 theme/（与用户自定义主题同目录）
        val themeDir = File(extDir, "theme").apply { mkdirs() }
        themeAssets.forEach { name ->
            installAsset("bundled/themes/$name", File(themeDir, name)).let { installedCount += it }
        }

        // 图标主题：安装到 icon_themes/
        val iconThemeDir = File(extDir, "icon_themes").apply { mkdirs() }
        iconThemeAssets.forEach { name ->
            installAsset("bundled/icon_themes/$name", File(iconThemeDir, name)).let { installedCount += it }
        }

        // 字体：安装到 fonts/（「字体设定」与成套主题的按键副字体都从这里取）
        val fontDir = UserConfigFiles.fontsDir() ?: File(extDir, "fonts").apply { mkdirs() }
        fontAssets.forEach { name ->
            installAsset("bundled/fonts/$name", File(fontDir, name)).let { installedCount += it }
        }

        if (installedCount > 0) {
            Timber.i("Bundled presets installed %d file(s)", installedCount)
        }
    }

    /**
     * 安装单个 asset。返回 1 表示本次实际写出了文件，0 表示跳过（已处理/已存在/读取失败）。
     */
    private fun installAsset(assetPath: String, dest: File, assetBytes: ByteArray? = readAsset(assetPath)): Int {
        val bytes = assetBytes ?: return 0
        val tag = "$assetPath#${bytes.size}"
        val missing = !dest.isFile
        val previousDigest = knownOriginalDigest(assetPath, dest, assetSizes[assetPath])
        val updateTag = previousDigest?.let { "$tag#from-sha256=$it" } ?: tag
        // Length is only a cheap filter. Unknown content, including same-length edits,
        // must survive even when a legacy skip marker or old registration exists.
        if (!missing && (previousDigest == null || updateTag in handled)) {
            mark(tag)
            return 0
        }
        runCatching {
            dest.parentFile?.mkdirs()
            org.fcitx.fcitx5.android.utils.FileUtil.writeAtomically(dest) { it.write(bytes) }
        }.onFailure {
            Timber.w(it, "Failed to install bundled asset %s", assetPath)
            return 0
        }
        mark(tag, updateTag)
        Timber.d("Installed bundled asset %s", assetPath)
        return 1
    }

    private fun knownOriginalDigest(assetPath: String, file: File, sizes: Set<Int>?): String? {
        val allowed = originalAssetDigests[assetPath] ?: return null
        val registeredSizes = sizes ?: return null
        if (!file.isFile || registeredSizes.none { file.length() == it.toLong() }) return null
        return runCatching {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                var total = 0L
                val limit = registeredSizes.maxOrNull()!!.toLong()
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= limit) { "Bundled asset changed while fingerprinting" }
                    digest.update(buffer, 0, count)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }.takeIf { it in allowed }
        }.getOrNull()
    }

    private fun readAsset(assetPath: String): ByteArray? {
        return runCatching {
            appContext.assets.open(assetPath).use { it.readBytes() }
        }.onFailure {
            Timber.w(it, "Failed to read bundled asset %s", assetPath)
        }.getOrNull()
    }

    /**
     * 首次铺完内置布局后，把"布局文件"选择指向第一份内置布局，让用户开机即得完整布局；
     * 用户已选择过其它 profile 时保持其选择不动。改名迁移每次都会执行；
     * [allowDefaultProfileSelection] 为 false 时连显式选择 "default" 也保留，
     * 避免每次启动都把默认布局改回第一套内置布局。
     */
    private fun ensureLayoutProfile(allowDefaultProfileSelection: Boolean) {
        val keyboardPrefs = AppPrefs.getInstance().keyboard
        val current = keyboardPrefs.textKeyboardLayoutProfile.getValue()
        // 蓝狐狸改名为普蓝：只有旧文件确实不存在（原版已在本轮退役）时才迁移。
        // 旧文件还在说明用户改过它，那是用户自己的布局，不能把选择悄悄换到另一份。
        if (current == "蓝狐狸") {
            val renamed = "普蓝"
            val oldFile = UserConfigFiles.textKeyboardLayoutJson(current)
            if (oldFile?.exists() != true &&
                UserConfigFiles.textKeyboardLayoutJson(renamed)?.exists() == true
            ) {
                keyboardPrefs.textKeyboardLayoutProfile.setValue(renamed)
                return
            }
        }
        if (current != UserConfigFiles.DEFAULT_TEXT_KEYBOARD_LAYOUT_PROFILE) {
            // 用户已选择过：仅当指向的文件确实不存在时才回退
            val file = UserConfigFiles.textKeyboardLayoutJson(current)
            if (file?.exists() == true) return
        } else {
            // 显式选择 "default" 时保留其选择；首次铺内置布局时才自动落到第一套。
            // 同时不覆盖用户自己放在 config/TextKeyboardLayout.json 的默认布局。
            if (!allowDefaultProfileSelection) return
            if (UserConfigFiles.textKeyboardLayoutJson()?.exists() == true) return
        }
        val defaultProfile = layoutProfileOf(layoutAssets.first()) ?: return
        if (UserConfigFiles.textKeyboardLayoutJson(defaultProfile)?.exists() == true) {
            keyboardPrefs.textKeyboardLayoutProfile.setValue(defaultProfile)
        }
    }

    /**
     * 读取内置的 PopupPreset.json（默认弹出定义）。
     * 该文件不安装到用户目录：`config/PopupPreset.json` 一旦存在就会整体覆盖
     * 默认定义，因此内置定义只作为运行时 fallback 从 assets 直接读取。
     */
    fun readBundledPopupPreset(): Map<String, List<String>>? {
        val bytes = readAsset(POPUP_PRESET_ASSET) ?: return null
        return runCatching {
            val text = bytes.decodeToString()
            val stripped = org.fcitx.fcitx5.android.input.config.UserJsonConfigStore
                .stripLineComments(text)
            org.fcitx.fcitx5.android.input.config.UserJsonConfigStore.parser
                .decodeFromString<Map<String, List<String>>>(stripped)
        }.onFailure {
            Timber.w(it, "Failed to parse bundled popup preset")
        }.getOrNull()
    }
}
