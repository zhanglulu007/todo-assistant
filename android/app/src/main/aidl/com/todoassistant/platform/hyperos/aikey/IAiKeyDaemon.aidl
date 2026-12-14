package com.todoassistant.platform.hyperos.aikey;

interface IAiKeyDaemon {
    /** Push updated AiKeyConfig JSON to the UID 2000 daemon and apply system key overrides. */
    void updateConfigJson(String configJson) = 1;

    /** Read live AiKeyDaemonStatus JSON snapshot from the daemon. */
    String getStatusJson() = 2;

    /** Restore HyperOS Settings.System AI key values to their backed-up originals (or factory defaults). */
    boolean restoreSystemDefaults(String savedDoubleClick, String savedLongPress) = 3;

    /** Immediately execute an AiKeyAction JSON payload from UID 2000 (used by Settings test buttons). */
    boolean triggerActionJson(String actionJson) = 4;

    /** Query pinned home screen shortcuts (e.g. Alipay mini-programs like 胖乖生活) via dumpsys shortcut. */
    String listPinnedShortcutsJson() = 5;

    /** Preview a hardware prebaked X-axis haptic effect ID via UID 2000 vibrator_manager. */
    boolean previewHaptic(int effectId) = 6;

    /** Shizuku standard UserService teardown transaction (16777114). */
    void destroy() = 16777114;
}
