package com.construct.messenger.diagnostics

import uniffi.construct_core.CoreLog
import uniffi.construct_core.CoreLogLevel
import uniffi.construct_core.setCoreLog

/**
 * What construct-core warns about, in the app's own log (vault TODO 418,
 * `decisions/core-log-reaches-the-app.md`). An ordinary conversation writes nothing here, so a
 * line is worth reading. The core cuts identifiers in it; [Log] hides fronts and addresses.
 */
object CoreLogLines : CoreLog {
    /**
     * Once, before the first other call into the core: a line written earlier is lost. A public
     * build has no log, so there the core is not asked for lines at all.
     */
    fun install() {
        if (Diagnostics.isAvailable) setCoreLog(this)
    }

    /** Called from the middle of a core operation, under its lock: nothing here may call the core. */
    override fun write(level: CoreLogLevel, area: String, line: String) {
        when (level) {
            CoreLogLevel.ERROR -> Log.e("core.$area", line)
            CoreLogLevel.WARNING -> Log.w("core.$area", line)
        }
    }
}
