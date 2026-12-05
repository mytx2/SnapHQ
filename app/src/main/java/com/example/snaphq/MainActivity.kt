package com.example.snaphq

import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.snaphq.video.ColorPreset
import com.example.snaphq.video.OptimizeOptions
import com.example.snaphq.video.VideoOptimizer

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        // إجبار الواجهة على الاتجاه من اليمين لليسار
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme {
                    MainScreen()
                }
            }
        }
    }
}

@Composable
fun MainScreen() {
    val context = LocalContext.current
    val videoOptimizer = remember { VideoOptimizer(context) }

    // متغيرات الحالة للواجهة
    var selectedPlatform by remember { mutableStateOf(0) } // 0: Snapchat 30fps, 1: Insta/TikTok 60fps
    var selectedColor by remember { mutableStateOf(ColorPreset.SNAPHD_SMART) }
    var enableMotionBlur by remember { mutableStateOf(true) }
    
    var isProcessing by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    // مشغل اختيار الفيديو
    val pickVideoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            isProcessing = true
            errorMessage = null
            progress = 0
            
            val targetFps = if (selectedPlatform == 0) 30 else 60
            val options = OptimizeOptions(
                targetFps = targetFps,
                colorPreset = selectedColor,
                enableMotionBlur = enableMotionBlur
            )

            videoOptimizer.optimizeAndShareToSnapchat(
                sourceUri = uri,
                options = options,
                onProgress = { percent -> progress = percent },
                onError = { exception -> 
                    isProcessing = false
                    errorMessage = exception.message ?: "حدث خطأ أثناء المعالجة"
                },
                onSuccess = { _ ->
                    isProcessing = false
                    progress = 100
                    Toast.makeText(context, "تمت المعالجة بنجاح!", Toast.LENGTH_SHORT).show()
                }
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF13151A)) // لون الخلفية الداكن
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        // العنوان الرئيسي
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Start
        ) {
            Text(
                text = "SnapHD",
                color = Color(0xFFFFEB3B),
                fontSize = 32.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Owned by my_tx2",
                color = Color.Gray,
                fontSize = 12.sp,
                modifier = Modifier
                    .background(Color(0xFF22252A), RoundedCornerShape(50))
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
        
        Text(
            text = "حسن جودة الفيديو قبل رفعه على سناب شات",
            color = Color.LightGray,
            fontSize = 14.sp,
            modifier = Modifier.padding(bottom = 24.dp)
        )

        // قسم وضع المنصة
        SettingCard(title = "وضع المنصة") {
            RadioOption(
                text = "سناب شات (1080p 30fps)",
                selected = selectedPlatform == 0,
                onClick = { selectedPlatform = 0 }
            )
            RadioOption(
                text = "إنستقرام / تيك توك (1080p 60fps)",
                selected = selectedPlatform == 1,
                onClick = { selectedPlatform = 1 }
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        // قسم نمط الألوان
        SettingCard(title = "نمط الألوان") {
            RadioOption(
                text = "طبيعي خام",
                selected = selectedColor == ColorPreset.NATURAL,
                onClick = { selectedColor = ColorPreset.NATURAL }
            )
            RadioOption(
                text = "SnapHD الذكي",
                selected = selectedColor == ColorPreset.SNAPHD_SMART,
                onClick = { selectedColor = ColorPreset.SNAPHD_SMART }
            )
            RadioOption(
                text = "سينمائي دافئ",
                selected = selectedColor == ColorPreset.CINEMA_WARM,
                onClick = { selectedColor = ColorPreset.CINEMA_WARM }
            )
            RadioOption(
                text = "تصوير LOG",
                selected = selectedColor == ColorPreset.LOG_REC709,
                onClick = { selectedColor = ColorPreset.LOG_REC709 }
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        // قسم الحركة
        SettingCard(title = "الحركة") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { enableMotionBlur = !enableMotionBlur }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "نعومة الحركة السينمائية (30→48/60)",
                    color = Color.White,
                    fontSize = 16.sp
                )
                Switch(
                    checked = enableMotionBlur,
                    onCheckedChange = { enableMotionBlur = it },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color(0xFFFFEB3B),
                        checkedTrackColor = Color(0xFF333600)
                    )
                )
            }
        }

        Spacer(modifier = Modifier.height(32.dp))

        // زر المعالجة
        Button(
            onClick = { pickVideoLauncher.launch("video/*") },
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFFEB3B)),
            shape = RoundedCornerShape(16.dp),
            enabled = !isProcessing
        ) {
            if (isProcessing) {
                CircularProgressIndicator(color = Color.Black, modifier = Modifier.size(24.dp))
                Spacer(modifier = Modifier.width(12.dp))
                Text("جاري المعالجة... $progress%", color = Color.Black, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            } else {
                Text("اختر فيديو وابدأ المعالجة", color = Color.Black, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        }

        // عرض رسالة الخطأ إن وجدت
        errorMessage?.let {
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "خطأ: $it",
                color = Color.Red,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(modifier = Modifier.weight(1f)) // دفع الحقوق للأسفل

        // حقوق النشر
        Text(
            text = "© 2026 SnapHD Engine. All rights reserved.",
            color = Color.Gray,
            fontSize = 12.sp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 32.dp, bottom = 16.dp),
            textAlign = TextAlign.Center
        )
    }
}

@Composable
fun SettingCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF1C1E24), RoundedCornerShape(16.dp))
            .padding(16.dp)
    ) {
        Text(
            text = title,
            color = Color(0xFFFFEB3B),
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
            textAlign = TextAlign.End // محاذاة لليمين
        )
        content()
    }
}

@Composable
fun RadioOption(text: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween // النص يمين والزر يسار
    ) {
        Text(
            text = text,
            color = Color.White,
            fontSize = 16.sp
        )
        RadioButton(
            selected = selected,
            onClick = onClick,
            colors = RadioButtonDefaults.colors(
                selectedColor = Color(0xFFFFEB3B),
                unselectedColor = Color.Gray
            )
        )
    }
}
