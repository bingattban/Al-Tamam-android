package com.altamam.app

class TestRepository {
    var trustedCalls = 0
    fun runTrustedScheduledRollover(): Int { trustedCalls++; return 1 }
}
class AlTamamApp {
    val repository = TestRepository()
    fun requestRolloverCatchUp() { repository.runTrustedScheduledRollover() }
    companion object { val instance = AlTamamApp() }
}
