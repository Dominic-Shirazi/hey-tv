// The one pairing code a Player has out at a time: 4 digits, valid 2 minutes, 5 tries.

package dev.shirazi.heytv.server

import java.security.SecureRandom

object Pairing {
    enum class Result { OK, WRONG, EXPIRED }

    private val rnd = SecureRandom()
    private var code: String? = null
    private var expires = 0L
    private var triesLeft = 0

    @Synchronized
    fun newCode(): String {
        code = "%04d".format(rnd.nextInt(10_000))
        expires = System.currentTimeMillis() + 120_000
        triesLeft = 5
        return code!!
    }

    @Synchronized
    fun check(attempt: String): Result {
        val c = code
        if (c == null || System.currentTimeMillis() > expires || triesLeft <= 0) { code = null; return Result.EXPIRED }
        if (attempt.trim() == c) { code = null; return Result.OK }
        triesLeft--
        return Result.WRONG
    }
}
