package com.calebms.ciphersilo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.calebms.ciphersilo.ui.theme.CipherSiloTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CipherSiloTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    ScaffoldHomeScreen(
                        flavor = BuildConfig.DISTRIBUTION_FLAVOR,
                        versionName = BuildConfig.VERSION_NAME
                    )
                }
            }
        }
    }
}

@Composable
private fun ScaffoldHomeScreen(
    flavor: String,
    versionName: String
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "CipherSilo",
            style = MaterialTheme.typography.headlineLarge
        )
        Text(
            text = "M0 Scaffold • Flavor: $flavor • v$versionName",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 8.dp)
        )
    }
}
