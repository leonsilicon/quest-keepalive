package io.github.leonsilicon.questkeepalive

/** The Rust core (core/): connects to the headset's own adbd. Its calls block: never call them on the main thread. */
object Core {
    init {
        System.loadLibrary("quest_keepalive_core")
    }

    /** Runs the actions in [optionsJson] (see core/src/keepalive.rs `Options`) and returns the `Report` as JSON. */
    @JvmStatic external fun run(optionsJson: String): String

    /** Whether something accepts TCP connections on 127.0.0.1:[port]. */
    @JvmStatic external fun listening(port: Int): Boolean
}
