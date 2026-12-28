package com.construct.messenger.devicelink

/** A scanned text meant as a device-link code: read by the core, refused by name if it does not read. */
fun isDeviceLinkText(text: String): Boolean = text.startsWith("konstruct://link")

/** The same for the code a linked device shows to be known by (`DeviceCodeRepository`). */
fun isDeviceCodeText(text: String): Boolean = text.startsWith("konstruct://check?")

/** The same for the code of a contact who waits for the chat with their past account (`readTakeChatQr`). */
fun isTakeChatText(text: String): Boolean = text.startsWith("konstruct://take-chat?")
