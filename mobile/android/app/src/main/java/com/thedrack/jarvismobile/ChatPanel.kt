package com.thedrack.jarvismobile

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** Mensagem da conversa. Fica só em memória: não é persistida no aparelho. */
data class ChatMessage(val id: Long, val fromUser: Boolean, val text: String, val isError: Boolean = false)

/** Tela de conversa: histórico, campo de texto, microfone sob demanda e envio. */
@Composable
fun ChatPanel(
    modifier: Modifier,
    messages: List<ChatMessage>,
    draft: String,
    busy: Boolean,
    listening: Boolean,
    voiceAvailable: Boolean,
    statusLine: String,
    notice: String?,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onMic: () -> Unit
) {
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }

    Column(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .size(6.dp)
                    .background(
                        if (listening) JarvisColors.Amber else JarvisColors.Mint,
                        RoundedCornerShape(1.dp)
                    )
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (listening) "Ouvindo… fale agora" else statusLine,
                style = MaterialTheme.typography.labelSmall,
                color = if (listening) JarvisColors.Amber else JarvisColors.Muted,
                modifier = Modifier.weight(1f)
            )
            if (busy) {
                HudPill("Pensando", JarvisColors.Amber)
            } else {
                HudPill("Pronto", JarvisColors.Mint)
            }
        }
        Text(
            "Toque em Falar para ditar; o microfone não fica ligado em segundo plano.",
            style = MaterialTheme.typography.bodySmall,
            color = JarvisColors.Muted,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp)
        )
        notice?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.Amber,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp)
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(vertical = 8.dp)
        ) {
            if (messages.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    JarvisOrb(active = !busy, diameter = 56.dp)
                    Text(
                        "Comece uma conversa",
                        style = MaterialTheme.typography.titleSmall,
                        color = JarvisColors.Ink,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                    Text(
                        "Escreva abaixo ou toque em Falar para usar a voz. " +
                            "O histórico fica só em memória.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp)
                ) {
                    items(messages, key = { it.id }) { message -> MessageBubble(message) }
                }
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(JarvisColors.Bg)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = onDraftChange,
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Escreva ou fale com o Jarvis", color = JarvisColors.Dim) },
                maxLines = 4,
                enabled = !busy,
                shape = RoundedCornerShape(2.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = JarvisColors.Mint,
                    unfocusedBorderColor = JarvisColors.Line,
                    disabledBorderColor = JarvisColors.Line,
                    focusedContainerColor = JarvisColors.Panel,
                    unfocusedContainerColor = JarvisColors.Panel,
                    disabledContainerColor = JarvisColors.Panel,
                    cursorColor = JarvisColors.Mint
                )
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onMic,
                    enabled = voiceAvailable && !busy,
                    shape = RoundedCornerShape(2.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (listening) JarvisColors.Amber else JarvisColors.Panel,
                        contentColor = if (listening) JarvisColors.Void else JarvisColors.Mint,
                        disabledContainerColor = JarvisColors.Panel,
                        disabledContentColor = JarvisColors.Dim
                    ),
                    border = BorderStroke(
                        1.dp,
                        if (listening) JarvisColors.Amber else JarvisColors.Line
                    )
                ) {
                    Text(if (listening) "Parar" else "Falar")
                }
                Button(
                    onClick = onSend,
                    enabled = draft.isNotBlank() && !busy,
                    shape = RoundedCornerShape(2.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = JarvisColors.Mint,
                        contentColor = JarvisColors.Surface
                    )
                ) {
                    Text(if (busy) "Aguarde…" else "Enviar")
                }
            }
        }
    }
}

@Composable
private fun MessageBubble(message: ChatMessage) {
    val accent = when {
        message.isError -> JarvisColors.Red
        message.fromUser -> JarvisColors.Mint
        else -> JarvisColors.Aqua
    }
    val container = when {
        message.isError -> MaterialTheme.colorScheme.errorContainer
        message.fromUser -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
        horizontalAlignment = if (message.fromUser) Alignment.End else Alignment.Start
    ) {
        Text(
            if (message.fromUser) "Você" else if (message.isError) "Aviso" else "Jarvis",
            style = MaterialTheme.typography.labelSmall,
            color = accent,
            modifier = Modifier.padding(horizontal = 2.dp, vertical = 2.dp)
        )
        Surface(
            color = container,
            shape = RoundedCornerShape(2.dp),
            border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
            modifier = Modifier.widthIn(max = 300.dp)
        ) {
            Text(
                message.text,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = JarvisColors.Ink
            )
        }
    }
}
