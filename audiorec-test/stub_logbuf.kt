
package id.co.tongchuanyi
object LogBuf {
    val lines = mutableListOf<String>()
    fun log(msg: String) { lines.add(msg) }
}
