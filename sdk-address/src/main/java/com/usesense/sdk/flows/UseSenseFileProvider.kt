package com.usesense.sdk.flows

import androidx.core.content.FileProvider

/**
 * The SDK's own FileProvider, so its authority and paths never collide with a
 * FileProvider the host app declares. It only serves the capture directory in
 * usesense_file_paths.xml, and only to the camera app a capture is handed to.
 */
internal class UseSenseFileProvider : FileProvider()
