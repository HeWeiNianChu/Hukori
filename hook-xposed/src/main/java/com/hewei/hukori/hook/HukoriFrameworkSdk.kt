package com.hewei.hukori.hook

import android.annotation.SuppressLint
import android.content.Context
import android.service.notification.StatusBarNotification
import android.telephony.SubscriptionManager
import android.view.InputDevice

/** These exact members are public Java methods in AOSP android-8.0.0_r1, marked @hide then.
 * Their SDK publication in API29 is not their platform introduction. Keep the platform call,
 * caller identity, errors and live values; inline access adds no cache, reflection or queue.
 * See docs/product/application-sets-hook-lint-20261201.md and its pinned source manifest. */
@get:SuppressLint("NewApi")
internal inline val Context.hukoriOpPackageName: String get() = opPackageName

@get:SuppressLint("NewApi")
internal inline val StatusBarNotification.hukoriUid: Int get() = uid

@get:SuppressLint("NewApi")
internal inline val InputDevice.hukoriExternal: Boolean get() = isExternal

@SuppressLint("NewApi")
@Suppress("NOTHING_TO_INLINE")
internal inline fun hukoriSubscriptionSlotIndex(id: Int): Int = SubscriptionManager.getSlotIndex(id)

@SuppressLint("NewApi")
@Suppress("NOTHING_TO_INLINE")
internal inline fun hukoriValidSubscriptionId(id: Int): Boolean = SubscriptionManager.isValidSubscriptionId(id)
