package com.secretarrow.flap.testing

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Creates a fresh file-backed Preferences DataStore for one test. Robolectric provides the
 * application context; the store lives in a unique temp file so tests can never see each
 * other's writes and nothing leaks between test runs.
 */
fun newTestDataStore(tag: String): DataStore<Preferences> {
    val context = ApplicationProvider.getApplicationContext<Context>()
    return PreferenceDataStoreFactory.create(
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
        produceFile = { File.createTempFile("fl-$tag", ".preferences_pb", context.cacheDir) },
    )
}
