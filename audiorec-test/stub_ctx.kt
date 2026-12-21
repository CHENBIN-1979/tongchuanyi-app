
package android.content
open class Context {
    open fun getExternalFilesDir(type: String?): java.io.File? = null
    open val filesDir: java.io.File get() = java.io.File("/tmp")
}
