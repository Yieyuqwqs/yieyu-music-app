package com.yieyu.music



internal data class NotificationHealth(
    val permissionGranted: Boolean,
    val notificationsEnabled: Boolean,
    val channelImportance: Int?,
    val lockscreenVisibility: Int?,
    val ignoringBatteryOptimizations: Boolean,
)
