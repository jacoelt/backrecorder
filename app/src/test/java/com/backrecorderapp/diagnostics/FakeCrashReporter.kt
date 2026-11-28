package com.backrecorderapp.diagnostics

class FakeCrashReporter : CrashReporter {

    val collectionStates = mutableListOf<Boolean>()
    val nonFatals = mutableListOf<Pair<Throwable, String>>()
    val keys = mutableMapOf<String, String>()
    val logs = mutableListOf<String>()

    override fun setCollectionEnabled(enabled: Boolean) {
        collectionStates += enabled
    }

    override fun recordNonFatal(throwable: Throwable, context: String) {
        nonFatals += throwable to context
    }

    override fun setKey(name: String, value: String) {
        keys[name] = value
    }

    override fun log(message: String) {
        logs += message
    }
}
