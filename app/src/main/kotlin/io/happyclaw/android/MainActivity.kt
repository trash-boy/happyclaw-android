package io.happyclaw.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.*
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class FoundationViewModel : ViewModel() {
    private val demo = MutableStateFlow(false)
    val isDemo = demo.asStateFlow()

    fun enterDemo() {
        demo.value = true
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as HappyClawApplication).container
        setContent {
            val preferences by
                container.appearance.preferences.collectAsState(initial = AppearancePreferences())
            val model: FoundationViewModel =
                viewModel(
                    factory =
                        object : ViewModelProvider.Factory {
                            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                                require(
                                    modelClass.isAssignableFrom(FoundationViewModel::class.java)
                                )
                                @Suppress("UNCHECKED_CAST")
                                return FoundationViewModel() as T
                            }
                        }
                )
            val demo by model.isDemo.collectAsState()
            HappyClawTheme(preferences) {
                val navigation = rememberNavController()
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    NavHost(navigation, startDestination = "foundation") {
                        composable("foundation") {
                            Column(
                                Modifier.fillMaxSize().padding(24.dp),
                                verticalArrangement =
                                    Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    stringResource(R.string.app_name),
                                    style = MaterialTheme.typography.headlineLarge,
                                )
                                Text(stringResource(R.string.placeholder))
                                if (demo)
                                    Text(
                                        stringResource(
                                            R.string.demo_summary,
                                            HappyClawFixtures.workspaces.size,
                                            HappyClawFixtures.agentProfiles.size,
                                        )
                                    )
                                else
                                    Button(onClick = model::enterDemo) {
                                        Text(stringResource(R.string.demo))
                                    }
                            }
                        }
                    }
                }
            }
        }
    }
}
