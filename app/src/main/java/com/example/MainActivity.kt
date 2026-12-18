package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ai.configureAppCheck
import com.example.ui.SubTubeScreen
import com.example.ui.SubTubeViewModel
import com.example.ui.theme.SubTubeTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Configure Firebase App Check with launch intent before UI or ViewModel creation.
        configureAppCheck(this, intent)

        enableEdgeToEdge()
        setContent {
            SubTubeTheme {
                val subTubeViewModel: SubTubeViewModel = viewModel()
                SubTubeScreen(viewModel = subTubeViewModel)
            }
        }
    }
}
