package com.vvfile.app.data.model

/**
 * 安装包的文件名规则。
 *
 * 浏览器/微信/QQ 这类下载器怕重名覆盖，会把 `app.apk` 存成 `app.apk.1`、`app.apk.2`…
 * 这种文件内容就是正常 APK，只是尾巴上多了个序号。以前只认 `.apk` 结尾，
 * 于是这些包既没有 APK 图标、也点不出「安装」，只能当未知文件。
 *
 * 这里把「数字尾巴」剥掉再判定，同时保证 `a.apk.zip`、`a.apks` 这类不算安装包。
 */
object ApkNames {

    /** 结尾的 `.1` / `.12` 这种下载器序号；最多剥三层，避免病态文件名死循环。 */
    private val TRAILING_INDEX = Regex("\\.\\d{1,3}$")

    private const val APK_SUFFIX = ".apk"

    /** `x.apk`、`x.APK`、`x.apk.1`、`x.apk.1.1` 都算安装包。 */
    fun isApkName(name: String): Boolean {
        if (name.endsWith(APK_SUFFIX, ignoreCase = true)) return true
        var current = name
        repeat(3) {
            val stripped = TRAILING_INDEX.replace(current, "")
            if (stripped == current || stripped.isEmpty()) return false
            current = stripped
            if (current.endsWith(APK_SUFFIX, ignoreCase = true)) return true
        }
        return current.endsWith(APK_SUFFIX, ignoreCase = true)
    }

    /** 同一个判断，传入任意路径（取最后一段名字）。 */
    fun isApkPath(path: String): Boolean = isApkName(path.substringAfterLast('/'))

    /**
     * 名字里带下载器序号的安装包。
     *
     * 这种文件交给 `pm install` 之前最好换个 `.apk` 结尾的名字
     * （安装器本身不看扩展名，但改名的副本更保险，也方便出问题时人工核对）。
     */
    fun hasDownloadSuffix(name: String): Boolean =
        isApkName(name) && !name.endsWith(APK_SUFFIX, ignoreCase = true)
}
