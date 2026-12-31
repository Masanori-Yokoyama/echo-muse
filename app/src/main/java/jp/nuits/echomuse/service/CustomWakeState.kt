package jp.nuits.echomuse.service

import jp.nuits.echomuse.wake.CustomWakeEngine
import jp.nuits.echomuse.wake.DtwMatcher

enum class WakeTriggerSource(val diagnosticEvent: String) {
    TAP("manual"),
    WAKEWORD_MODEL("wake_model"),
    WAKEWORD_CUSTOM("wake_custom"),
}

enum class EnrollmentStep {
    SAMPLE_1,
    SAMPLE_2,
    SAMPLE_3,
    POSITIVE_TEST,
    NEGATIVE_TEST,
    READY_TO_SAVE,
}

data class CustomWakeEnrollmentState(
    val step: EnrollmentStep = EnrollmentStep.SAMPLE_1,
    val listening: Boolean = false,
    val sampleCount: Int = 0,
    val calibratedThreshold: Float = DtwMatcher.DEFAULT_THRESHOLD,
    val workingThreshold: Float = DtwMatcher.DEFAULT_THRESHOLD,
    val positiveScore: Float? = null,
    val positivePassed: Boolean = false,
    val negativeScore: Float? = null,
    val negativePassed: Boolean = false,
    val suggestedThreshold: Float? = null,
    val lastIssue: CustomWakeEngine.CaptureIssue? = null,
) {
    val canSave: Boolean get() = step == EnrollmentStep.READY_TO_SAVE
}
