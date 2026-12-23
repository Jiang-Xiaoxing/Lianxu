package app.lianxu.independent

/** Close the actual system picker (and any first-run permission prompt it opens) in draft/layout regression tests. */
internal fun cancelNativeImagePicker(){
    val instrument=androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
    val ui=instrument.uiAutomation
    val target=instrument.targetContext.packageName
    val deadline=android.os.SystemClock.uptimeMillis()+10000
    var dismissed=0
    var lastActionAt=0L
    var stableSince=0L
    while(android.os.SystemClock.uptimeMillis()<deadline){
        val active=ui.rootInActiveWindow?.packageName?.toString()
        val now=android.os.SystemClock.uptimeMillis()
        if(active==target){
            if(dismissed>0){
                if(stableSince==0L)stableSince=now
                // After a permission prompt closes, the picker can still launch; only return once the app stays foreground.
                if(now-stableSince>=900L)break
            }
            android.os.SystemClock.sleep(80)
            continue
        }
        stableSince=0L
        if(active!=null&&now-lastActionAt>=700L){
            check(ui.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)){"无法取消系统图片选择器"}
            dismissed++
            lastActionAt=android.os.SystemClock.uptimeMillis()
        }
        android.os.SystemClock.sleep(80)
    }
    check(ui.rootInActiveWindow?.packageName?.toString()==target){"无法取消系统图片选择器"}
    instrument.waitForIdleSync()
    android.os.SystemClock.sleep(350)
}
