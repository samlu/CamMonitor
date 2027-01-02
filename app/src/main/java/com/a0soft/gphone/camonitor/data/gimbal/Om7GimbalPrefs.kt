package com.a0soft.gphone.camonitor.data.gimbal

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.a0soft.gphone.om7ctl.om7.control.GimbalPose
import com.a0soft.gphone.om7ctl.om7.control.MountState

/**
 * Persisted non-security OM7 gimbal preferences stored on the Camera host (PA).
 * Lives inside `cammonitor_ui_prefs` (excluded from cloud backup / device transfer).
 */
interface GimbalPreferencesDataSource {
    fun isEnabled(): Boolean
    fun setEnabled(enabled: Boolean)
    fun getSavedAddress(): String?
    fun getSavedName(): String?
    fun saveDevice(address: String, name: String)
    fun clearDevice()
    fun isInvertPan(): Boolean
    fun setInvertPan(invert: Boolean)
    fun isInvertTilt(): Boolean
    fun setInvertTilt(invert: Boolean)
    fun isKeepBtConnected(): Boolean
    fun setKeepBtConnected(keep: Boolean)
    fun getHomePose(): GimbalPose?
    fun saveHomePose(pose: GimbalPose)
    fun clearHomePose()
}

class AndroidGimbalPreferences(context: Context) : GimbalPreferencesDataSource {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    override fun setEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_ENABLED, enabled) }
    }

    override fun getSavedAddress(): String? =
        prefs.getString(KEY_ADDRESS, null)?.trim()?.takeIf { it.isNotEmpty() }

    override fun getSavedName(): String? =
        prefs.getString(KEY_NAME, null)?.trim()?.takeIf { it.isNotEmpty() }

    override fun saveDevice(address: String, name: String) {
        prefs.edit {
            putString(KEY_ADDRESS, address.trim())
            putString(KEY_NAME, name.trim().ifEmpty { "OM7" })
        }
    }

    override fun clearDevice() {
        prefs.edit {
            remove(KEY_ADDRESS)
            remove(KEY_NAME)
            remove(KEY_HOME_SET)
            remove(KEY_HOME_PAN)
            remove(KEY_HOME_PITCH)
            remove(KEY_HOME_ROLL)
            remove(KEY_HOME_MOUNT)
        }
    }

    override fun isInvertPan(): Boolean = prefs.getBoolean(KEY_INVERT_PAN, true)

    override fun setInvertPan(invert: Boolean) {
        prefs.edit { putBoolean(KEY_INVERT_PAN, invert) }
    }

    override fun isInvertTilt(): Boolean = prefs.getBoolean(KEY_INVERT_TILT, true)

    override fun setInvertTilt(invert: Boolean) {
        prefs.edit { putBoolean(KEY_INVERT_TILT, invert) }
    }

    override fun isKeepBtConnected(): Boolean = prefs.getBoolean(KEY_KEEP_BT_CONNECTED, false)

    override fun setKeepBtConnected(keep: Boolean) {
        prefs.edit { putBoolean(KEY_KEEP_BT_CONNECTED, keep) }
    }

    override fun getHomePose(): GimbalPose? {
        if (!prefs.getBoolean(KEY_HOME_SET, false)) return null
        val pan = prefs.getFloat(KEY_HOME_PAN, Float.NaN)
        val pitch = prefs.getFloat(KEY_HOME_PITCH, Float.NaN)
        val roll = prefs.getFloat(KEY_HOME_ROLL, Float.NaN)
        if (!pan.isFinite() || !pitch.isFinite() || !roll.isFinite()) return null
        val mountName = prefs.getString(KEY_HOME_MOUNT, null)
        val mount = mountName?.let { runCatching { MountState.valueOf(it) }.getOrNull() } ?: MountState.UNKNOWN
        return GimbalPose(
            panMotorDeg = pan,
            pitchDeg = pitch,
            rollDeg = roll,
            mountState = mount
        )
    }

    override fun saveHomePose(pose: GimbalPose) {
        prefs.edit {
            putBoolean(KEY_HOME_SET, true)
            putFloat(KEY_HOME_PAN, pose.panMotorDeg)
            putFloat(KEY_HOME_PITCH, pose.pitchDeg)
            putFloat(KEY_HOME_ROLL, pose.rollDeg)
            putString(KEY_HOME_MOUNT, pose.mountState.name)
        }
    }

    override fun clearHomePose() {
        prefs.edit {
            remove(KEY_HOME_SET)
            remove(KEY_HOME_PAN)
            remove(KEY_HOME_PITCH)
            remove(KEY_HOME_ROLL)
            remove(KEY_HOME_MOUNT)
        }
    }

    companion object {
        private const val PREFS_NAME = "cammonitor_ui_prefs"
        private const val KEY_ENABLED = "om7_enabled"
        private const val KEY_ADDRESS = "om7_mac_address"
        private const val KEY_NAME = "om7_device_name"
        private const val KEY_INVERT_PAN = "om7_invert_pan"
        private const val KEY_INVERT_TILT = "om7_invert_tilt"
        private const val KEY_KEEP_BT_CONNECTED = "om7_keep_bt_connected"
        private const val KEY_HOME_SET = "om7_home_set"
        private const val KEY_HOME_PAN = "om7_home_pan"
        private const val KEY_HOME_PITCH = "om7_home_pitch"
        private const val KEY_HOME_ROLL = "om7_home_roll"
        private const val KEY_HOME_MOUNT = "om7_home_mount"
    }
}
