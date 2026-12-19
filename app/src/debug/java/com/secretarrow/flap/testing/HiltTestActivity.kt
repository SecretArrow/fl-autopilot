package com.secretarrow.flap.testing

import androidx.activity.ComponentActivity
import dagger.hilt.android.AndroidEntryPoint

/**
 * Empty Hilt host activity for Robolectric Compose UI tests of screens that call
 * `hiltViewModel()` (GuideScreen, AirdropScreen). Lives in the debug source set only —
 * never in release builds.
 */
@AndroidEntryPoint
class HiltTestActivity : ComponentActivity()
