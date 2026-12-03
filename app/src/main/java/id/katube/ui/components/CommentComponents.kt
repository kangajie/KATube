package id.katube.ui.components

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import id.katube.core.util.CommentUtils
import id.katube.core.util.TimeAgoUtils
import id.katube.data.model.CommentItem
import id.katube.data.model.CommentSortMode
import id.katube.data.model.GoogleAccount
import id.katube.ui.theme.Gold

@Composable
fun CommentsSheetContent(
    headerTitle: String,
    emptyText: String,
    comments: List<CommentItem>,
    isLoading: Boolean,
    userAccount: GoogleAccount?,
    likedCommentIds: Set<String>,
    dislikedCommentIds: Set<String>,
    onClose: () -> Unit,
    onToggleLikeComment: (String) -> Unit,
    onToggleDislikeComment: (String) -> Unit,
    onAddComment: (String, (Boolean, String) -> Unit) -> Unit,
    onEditComment: (String, String, (Boolean, String) -> Unit) -> Unit,
    onDeleteComment: (String, (Boolean, String) -> Unit) -> Unit,
    modifier: Modifier = Modifier,
    sortMode: CommentSortMode = CommentSortMode.TOP,
    onSortModeChange: (CommentSortMode) -> Unit = {},
    isLoadingMore: Boolean = false,
    hasMoreComments: Boolean = false,
    onLoadMoreComments: (() -> Unit)? = null,
    onAutoRefreshComments: (() -> Unit)? = null,
    showReplyLabel: Boolean = false,
) {
    val context = LocalContext.current
    var composerText by remember { mutableStateOf("") }
    var editingComment by remember { mutableStateOf<CommentItem?>(null) }
    var deletingComment by remember { mutableStateOf<CommentItem?>(null) }
    var isSubmitting by remember { mutableStateOf(false) }
    var isDeleting by remember { mutableStateOf(false) }

    // Auto-refresh komentar di latar belakang ketika komentar sudah pernah dimuat
    LaunchedEffect(Unit) {
        if (comments.isNotEmpty() && !isLoading) {
            onAutoRefreshComments?.invoke()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
    ) {
        // Header Komentar: Judul & Tombol Tutup X (tanpa tombol refresh manual)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = headerTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            IconButton(onClick = onClose) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Tutup",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Filter Chip: Teratas & Terbaru
        val isTop = sortMode == CommentSortMode.TOP
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (isTop) Gold else MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { onSortModeChange(CommentSortMode.TOP) }
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            ) {
                Text(
                    text = "Teratas",
                    color = if (isTop) Color.Black else MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                )
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (!isTop) Gold else MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { onSortModeChange(CommentSortMode.NEWEST) }
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            ) {
                Text(
                    text = "Terbaru",
                    color = if (!isTop) Color.Black else MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        if (isLoading && comments.isNotEmpty()) {
            LinearProgressIndicator(
                color = Gold,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp),
            )
        }

        // Daftar Komentar
        if (isLoading && comments.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(color = Gold)
            }
        } else if (comments.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = emptyText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            val orderedComments = remember(comments, sortMode) {
                if (sortMode == CommentSortMode.TOP) {
                    comments.sortedByDescending { it.isUserComment }
                } else {
                    comments.sortedByDescending { it.id.startsWith("user_") || it.uploadDateText == "Baru saja" }
                }
            }

            val listState = rememberLazyListState()
            val shouldLoadMore by remember(listState, hasMoreComments, isLoadingMore, isLoading) {
                derivedStateOf {
                    val info = listState.layoutInfo
                    val total = info.totalItemsCount
                    val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
                    hasMoreComments && !isLoadingMore && !isLoading && total > 0 && lastVisible >= total - 4
                }
            }

            LaunchedEffect(shouldLoadMore) {
                if (shouldLoadMore) {
                    onLoadMoreComments?.invoke()
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(vertical = 8.dp),
            ) {
                itemsIndexed(orderedComments, key = { index, comment -> "${comment.id}_$index" }) { _, comment ->
                    CommentRowItem(
                        comment = comment,
                        isLiked = likedCommentIds.contains(comment.id),
                        isDisliked = dislikedCommentIds.contains(comment.id),
                        showReplyLabel = showReplyLabel,
                        onLikeClick = { onToggleLikeComment(comment.id) },
                        onDislikeClick = { onToggleDislikeComment(comment.id) },
                        onEdit = {
                            editingComment = comment
                            composerText = comment.text
                        },
                        onDelete = {
                            deletingComment = comment
                        },
                    )
                }

                if (isLoadingMore) {
                    item(key = "comments_loading_more") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(
                                color = Gold,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }
            }
        }

        // Banner Mode Edit Komentar
        val activeEditing = editingComment
        if (activeEditing != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Gold.copy(alpha = 0.14f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Mengedit komentar Anda",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = Gold,
                    )
                    Text(
                        text = activeEditing.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(
                    onClick = {
                        editingComment = null
                        composerText = ""
                    },
                    enabled = !isSubmitting,
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Batal edit",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
        }

        // Bar Input Komentar Bawah: Avatar Pengguna + Input Teks + Tombol Kirim/Simpan
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(vertical = 10.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f))
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val avatarUrl = remember(userAccount?.avatarUrl) {
                CommentUtils.sanitizeImageUrl(userAccount?.avatarUrl)
            }
            if (!avatarUrl.isNullOrEmpty()) {
                AsyncImage(
                    model = avatarUrl,
                    contentDescription = userAccount?.displayName ?: "Profil",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(Gold.copy(alpha = 0.2f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = userAccount?.displayName?.firstOrNull()?.uppercase() ?: "A",
                        fontWeight = FontWeight.Bold,
                        color = Gold,
                        fontSize = 13.sp,
                    )
                }
            }

            Spacer(modifier = Modifier.width(6.dp))

            val placeholder = when {
                activeEditing != null -> "Edit komentar Anda..."
                userAccount?.isLoggedIn == true -> "Tulis komentar publik..."
                else -> "Masuk akun Google untuk berkomentar..."
            }
            BasicTextField(
                value = composerText,
                onValueChange = { composerText = it },
                enabled = !isSubmitting,
                cursorBrush = SolidColor(Gold),
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface
                ),
                singleLine = false,
                maxLines = 4,
                decorationBox = { innerTextField ->
                    if (composerText.isEmpty()) {
                        Text(
                            text = placeholder,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    innerTextField()
                }
            )
            IconButton(
                onClick = {
                    val trimmed = composerText.trim()
                    if (trimmed.isEmpty() || isSubmitting) return@IconButton
                    val editTarget = editingComment
                    if (editTarget != null) {
                        if (trimmed == editTarget.text.trim()) {
                            editingComment = null
                            composerText = ""
                            return@IconButton
                        }
                        isSubmitting = true
                        onEditComment(editTarget.id, trimmed) { success, msg ->
                            isSubmitting = false
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            if (success) {
                                editingComment = null
                                composerText = ""
                            }
                        }
                    } else {
                        isSubmitting = true
                        onAddComment(trimmed) { success, msg ->
                            isSubmitting = false
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            if (success) {
                                composerText = ""
                            }
                        }
                    }
                },
                enabled = !isSubmitting && composerText.isNotBlank(),
                modifier = Modifier.size(36.dp),
            ) {
                if (isSubmitting) {
                    CircularProgressIndicator(
                        color = Gold,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                    )
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = if (activeEditing != null) "Simpan edit" else "Kirim",
                        tint = if (composerText.isNotBlank()) Gold else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }

    // Dialog Konfirmasi Hapus Komentar Sendiri
    val pendingDelete = deletingComment
    if (pendingDelete != null) {
        AlertDialog(
            onDismissRequest = { if (!isDeleting) deletingComment = null },
            title = {
                Text(
                    text = "Hapus komentar?",
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Text("Komentar Anda akan dihapus secara permanen dari YouTube.")
            },
            confirmButton = {
                TextButton(
                    enabled = !isDeleting,
                    onClick = {
                        isDeleting = true
                        onDeleteComment(pendingDelete.id) { success, msg ->
                            isDeleting = false
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            if (success) {
                                if (editingComment?.id == pendingDelete.id) {
                                    editingComment = null
                                    composerText = ""
                                }
                                deletingComment = null
                            } else {
                                deletingComment = null
                            }
                        }
                    },
                ) {
                    if (isDeleting) {
                        CircularProgressIndicator(
                            color = MaterialTheme.colorScheme.error,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp),
                        )
                    } else {
                        Text(
                            text = "Hapus",
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isDeleting,
                    onClick = { deletingComment = null },
                ) {
                    Text("Batal")
                }
            },
        )
    }
}

@Composable
fun CommentRowItem(
    comment: CommentItem,
    isLiked: Boolean = false,
    isDisliked: Boolean = false,
    showReplyLabel: Boolean = false,
    onLikeClick: () -> Unit = {},
    onDislikeClick: () -> Unit = {},
    onEdit: () -> Unit = {},
    onDelete: () -> Unit = {},
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        val cleanCommentAvatar = remember(comment.authorAvatarUrl) {
            CommentUtils.sanitizeImageUrl(comment.authorAvatarUrl)
        }
        if (!cleanCommentAvatar.isNullOrEmpty()) {
            AsyncImage(
                model = cleanCommentAvatar,
                contentDescription = comment.authorName,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = comment.displayAuthorName.removePrefix("@").firstOrNull()?.uppercase() ?: "U",
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f, fill = false),
                ) {
                    Text(
                        text = comment.displayAuthorName,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!comment.uploadDateText.isNullOrEmpty()) {
                        val formattedCommentDate = TimeAgoUtils.format(null, comment.uploadDateText)
                        val editedSuffix = if (
                            comment.isEdited &&
                            !formattedCommentDate.contains("diedit", ignoreCase = true) &&
                            !formattedCommentDate.contains("edited", ignoreCase = true)
                        ) " (diedit)" else ""
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "• $formattedCommentDate$editedSuffix",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 11.sp,
                            maxLines = 1,
                        )
                    } else if (comment.isEdited) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "• (diedit)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 11.sp,
                        )
                    }
                }

                if (comment.isUserComment) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(
                            onClick = onEdit,
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Edit,
                                contentDescription = "Edit komentar",
                                tint = Gold,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        IconButton(
                            onClick = onDelete,
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteOutline,
                                contentDescription = "Hapus komentar",
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = CommentUtils.cleanCommentText(comment.text),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                lineHeight = 18.sp,
            )

            Spacer(modifier = Modifier.height(6.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onLikeClick() }
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                ) {
                    Icon(
                        imageVector = if (isLiked) Icons.Default.ThumbUp else Icons.Outlined.ThumbUp,
                        contentDescription = "Suka",
                        tint = if (isLiked) Gold else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                    val effectiveCount = (comment.likeCount + if (isLiked) 1 else 0).coerceAtLeast(0)
                    if (effectiveCount > 0) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (effectiveCount >= 1000) String.format("%.1f rb", effectiveCount / 1000f) else "$effectiveCount",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isLiked) Gold else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onDislikeClick() }
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                ) {
                    Icon(
                        imageVector = if (isDisliked) Icons.Default.ThumbDown else Icons.Outlined.ThumbDown,
                        contentDescription = "Tidak Suka",
                        tint = if (isDisliked) Gold else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }

                if (showReplyLabel) {
                    Text(
                        text = "Balas",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}
