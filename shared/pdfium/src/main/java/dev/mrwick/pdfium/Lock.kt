package dev.mrwick.pdfium

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Writes the PDF [from] to [to], so that nobody can read it without the [password]. This is AES with a key of 256
 * bits, as in ISO 32000-2, 7.6. Throws an exception if it does not work, and then [to] is of no use.
 *
 * [from] must come from [Pdfium.save] or [shrink], because this reads only the simple kind of PDF that PDFium writes. Slow.
 */
fun lock(from: File, to: File, password: String) {
    val word = normal(password).toByteArray()
    require(word.size in 1..127) // Some readers use only the first 127 bytes, and some use all.
    val file = PdfFile(from)
    val key = random(32)
    to.outputStream().buffered(1 shl 16).use { out ->
        file.copy(out, encrypt = rules(key, word)) { number ->
            val old = file.stream(number)
            if (old == null) { new -> new.put(lockStrings(file.text(number), key)) }
            else if (old.entries["Filter"]?.contains("/Crypt") == true) null // The file says itself how to read this one.
            else { new ->
                // Always full blocks of 16 bytes, with a random one first.
                val length = 16 + (old.length / 16 + 1) * 16
                new.put("<<${old.entries.filterKeys { it != "Length" }.entries.joinToString("") { "/${it.key} ${lockStrings(it.value, key)}" }}/Length $length>>stream\r\n")
                encrypt(file.data(old), key, new)
                new.put("\r\nendstream")
            }
        }
    }
}

/**
 * Writes [from] to [to] without what is left of an old password. [Pdfium.save] opens the lock, but it keeps the data to
 * check the password in the file. A computer could find the password with that, and people use one in many places.
 */
fun forgetPassword(from: File, to: File) {
    val file = PdfFile(from)
    to.outputStream().buffered(1 shl 16).use { out ->
        file.copy(out) { number ->
            val entries = file.dictionary(number).entries
            if (entries != null && entries["Filter"] == "/Standard" && "U" in entries && "O" in entries) { new -> new.put("null") } else null
        }
    }
}

/** The letters of a password can have several forms that look the same. The standard says which one to use. */
fun normal(password: String): String = Normalizer.normalize(password, Normalizer.Form.NFKC)

private fun random(size: Int) = ByteArray(size).also(SecureRandom()::nextBytes)

private fun aes(key: ByteArray, iv: ByteArray, padding: String = "NoPadding") =
    Cipher.getInstance("AES/CBC/$padding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv)) }

private fun hex(bytes: ByteArray) = bytes.joinToString("", "<", ">") { "%02X".format(it) }

private fun encrypt(data: ByteBuffer, key: ByteArray, to: Writer) {
    val start = random(16)
    val cipher = aes(key, start, "PKCS5Padding")
    to.put(start)
    val part = ByteArray(1 shl 16)
    while (data.hasRemaining()) {
        val size = minOf(part.size, data.remaining())
        data.get(part, 0, size)
        cipher.update(part, 0, size)?.let(to::put)
    }
    to.put(cipher.doFinal())
}

/** The entries that let a reader check the password and get the [key] of the file. */
private fun rules(key: ByteArray, word: ByteArray): String {
    fun pair(user: ByteArray): Pair<ByteArray, ByteArray> {
        val (check, open) = random(8) to random(8)
        return hash(word, check, user) + check + open to aes(hash(word, open, user), ByteArray(16)).doFinal(key)
    }
    // The owner has the same password, so whoever can open the file can also change it or take the password off.
    val (user, userKey) = pair(ByteArray(0))
    val (owner, ownerKey) = pair(user)
    val rights = -4 // All of them.
    val rightsBytes = ByteArray(4) { (rights shr it * 8).toByte() } + ByteArray(4) { -1 } + "Tadb".toByteArray() + random(4)
    val locked = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }.doFinal(rightsBytes)
    return "<</Filter/Standard/V 5/R 6/Length 256/P $rights/U ${hex(user)}/UE ${hex(userKey)}/O ${hex(owner)}/OE ${hex(ownerKey)}/Perms ${hex(locked)}" +
        "/CF<</StdCF<</AuthEvent/DocOpen/CFM/AESV3/Length 32>>>>/StmF/StdCF/StrF/StdCF/EncryptMetadata true>>"
}

/** Algorithm 2.B of the standard. It is slow on purpose, so that a computer cannot try many passwords. */
private fun hash(word: ByteArray, salt: ByteArray, user: ByteArray): ByteArray {
    var key = MessageDigest.getInstance("SHA-256").digest(word + salt + user)
    var round = 0
    while (true) {
        val once = word + key + user
        val many = ByteArray(once.size * 64) { once[it % once.size] }
        val mixed = aes(key.copyOf(16), key.copyOfRange(16, 32)).doFinal(many)
        val kind = listOf("SHA-256", "SHA-384", "SHA-512")[(0 until 16).sumOf { mixed[it].toInt() and 255 } % 3]
        key = MessageDigest.getInstance(kind).digest(mixed)
        round++
        if (round >= 64 && (mixed.last().toInt() and 255) <= round - 32) return key.copyOf(32)
    }
}

/** Encrypts each string in the [text] of an object. All else must stay readable, or nobody could open the file. */
private fun lockStrings(text: String, key: ByteArray): String {
    if ('(' !in text && '<' !in text) return text
    val signed = "/ByteRange" in text // The signature of a signed PDF stays readable.
    val out = StringBuilder(text.length)
    var at = 0
    var name = 0 // The start of the last name.
    while (at < text.length) {
        val start = at
        val string = when {
            text[at] == '(' -> ByteArrayOutputStream().also { at = readString(text, at, it) }.toByteArray()
            text.startsWith("<<", at) -> null.also { at += 2 }
            text[at] == '<' -> {
                at = text.indexOf('>', at) + 1
                check(at > 0)
                val digits = text.substring(start + 1, at - 1).filterNot(Char::isWhitespace)
                (if (digits.length % 2 == 0) digits else digits + "0").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            }
            else -> null.also {
                if (text[at] == '/') name = out.length
                at++
            }
        }
        if (string == null || (signed && out.substring(name).trim() == "/Contents")) out.append(text, start, at)
        else random(16).let { out.append(hex(it + aes(key, it, "PKCS5Padding").doFinal(string))) }
    }
    return out.toString()
}

/** Reads the string at [start], which is in round brackets. Returns the place after it. */
private fun readString(text: String, start: Int, to: ByteArrayOutputStream): Int {
    var at = start + 1
    var open = 1
    while (true) {
        val letter = text[at++]
        when (letter) {
            '(' -> open++
            ')' -> if (--open == 0) return at
            '\\' -> {
                val next = text[at++]
                when (next) {
                    in '0'..'7' -> {
                        var value = next - '0'
                        repeat(2) { if (text[at] in '0'..'7') value = value * 8 + (text[at++] - '0') }
                        to.write(value)
                    }
                    '\r' -> if (text[at] == '\n') at++ // The string goes on in the next line.
                    '\n' -> Unit
                    else -> to.write(mapOf('n' to 10, 'r' to 13, 't' to 9, 'b' to 8, 'f' to 12)[next] ?: next.code)
                }
                continue
            }
        }
        to.write(letter.code)
    }
}
