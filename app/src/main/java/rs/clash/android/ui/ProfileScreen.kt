package rs.clash.android.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ramcosta.composedestinations.annotation.Destination
import com.ramcosta.composedestinations.annotation.RootGraph
import com.ramcosta.composedestinations.navigation.DestinationsNavigator
import rs.clash.android.R
import rs.clash.android.model.ProfileType
import rs.clash.android.ui.components.ActiveProfileCard
import rs.clash.android.ui.components.ProfileCard
import rs.clash.android.ui.components.TextInfoDialog
import rs.clash.android.ui.components.VerificationResultCard
import rs.clash.android.ui.components.formatFileSize
import rs.clash.android.ui.components.rememberProfileTransfer
import rs.clash.android.viewmodel.ProfileDownload
import rs.clash.android.viewmodel.ProfileViewModel
import rs.clash.android.viewmodel.Verification
import java.io.Serializable

@Destination<RootGraph>()
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileScreen(
	navigator: DestinationsNavigator,
	modifier: Modifier = Modifier,
	vm: ProfileViewModel = viewModel(),
) {
	val context = LocalContext.current
	val openTransfer = rememberProfileTransfer(vm.transfer) { id -> vm.profiles.firstOrNull { it.id == id } }
	var dialog by rememberSaveable { mutableStateOf<ProfileDialog?>(null) }
	val download = vm.download
	val isDownloading = download is ProfileDownload.Running
	LaunchedEffect(download) {
		if (download is ProfileDownload.Succeeded) {
			val completedDialog = download.profileId?.let(ProfileDialog::Update) ?: ProfileDialog.Remote
			if (dialog == completedDialog) dialog = null
			vm.acknowledgeDownload()
		}
	}

	val launcher =
		rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
			if (uri != null) dialog = ProfileDialog.Name(uri.toString(), vm.displayName(context, uri))
		}

	(dialog as? ProfileDialog.Source)?.let { (source) ->
		AddProfileDialog(
			source = source,
			onSelect = { dialog = ProfileDialog.Source(it) },
			onDismiss = { dialog = null },
			onContinue = {
				dialog = null
				when (source) {
					ProfileSource.Local -> launcher.launch(arrayOf("*/*"))
					ProfileSource.Remote -> dialog = ProfileDialog.Remote
					ProfileSource.LocalSend -> openTransfer(null)
				}
			},
		)
	}

	// Info dialog
	if (dialog == ProfileDialog.Info) {
		TextInfoDialog(
			title = stringResource(R.string.profile_compatibility_title),
			content = stringResource(R.string.profile_compatibility_note),
			onDismiss = { dialog = null },
		)
	}

	// Update profile dialog
	val update = dialog as? ProfileDialog.Update
	vm.profiles.firstOrNull { it.id == update?.id }?.let { profile ->
		val updateUserAgent = rememberSaveable(profile.id) { mutableStateOf(profile.userAgent.orEmpty()) }
		val updateProxyUrl = rememberSaveable(profile.id) { mutableStateOf(profile.proxyUrl.orEmpty()) }
		val configuredProxyUrl = updateProxyUrl.value.trim().takeIf { it.isNotEmpty() }
		val effectiveConfiguredProxyUrl =
			configuredProxyUrl ?: profile.proxyUrl?.trim()?.takeIf { it.isNotEmpty() }
		val session by vm.vpnSession.collectAsStateWithLifecycle()
		val clashProxyUrl = session.localProxyUrl
		AlertDialog(
			onDismissRequest = {
				if (!isDownloading) {
					dialog = null
				}
			},
			title = { Text(stringResource(R.string.profile_update_config)) },
			text = {
				Column(
					verticalArrangement = Arrangement.spacedBy(8.dp),
					modifier = Modifier.verticalScroll(rememberScrollState()),
				) {
					Text(
						text = profile.name,
						style = MaterialTheme.typography.titleSmall,
						fontWeight = FontWeight.Bold,
					)
					if (isDownloading) {
						Text(
							text = stringResource(R.string.profile_downloading),
							style = MaterialTheme.typography.bodyMedium,
							fontWeight = FontWeight.Bold,
							color = MaterialTheme.colorScheme.primary,
						)
						val progress = download.progress
						if (progress != null && progress.total > 0U) {
							val percentage = (progress.downloaded.toFloat() / progress.total.toFloat())
							LinearProgressIndicator(
								progress = { percentage },
								modifier = Modifier.fillMaxWidth(),
							)
							Spacer(modifier = Modifier.height(4.dp))
							Row(
								modifier = Modifier.fillMaxWidth(),
								horizontalArrangement = Arrangement.SpaceBetween,
							) {
								Text(
									text = "${formatFileSize(progress.downloaded.toLong())} / ${formatFileSize(progress.total.toLong())}",
									style = MaterialTheme.typography.bodySmall,
									color = MaterialTheme.colorScheme.onSurfaceVariant,
								)
								Text(
									text = "${(percentage * 100).toInt()}%",
									style = MaterialTheme.typography.bodySmall,
									color = MaterialTheme.colorScheme.primary,
								)
							}
						} else {
							LinearProgressIndicator(
								modifier = Modifier.fillMaxWidth(),
							)
						}
						Spacer(modifier = Modifier.height(8.dp))
					}
					OutlinedTextField(
						value = updateUserAgent.value,
						onValueChange = { updateUserAgent.value = it },
						label = { Text(stringResource(R.string.profile_ua_label)) },
						placeholder = { Text(stringResource(R.string.profile_ua_placeholder)) },
						singleLine = true,
						modifier = Modifier.fillMaxWidth(),
						enabled = !isDownloading,
					)
					OutlinedTextField(
						value = updateProxyUrl.value,
						onValueChange = { updateProxyUrl.value = it },
						label = { Text(stringResource(R.string.profile_proxy_label)) },
						placeholder = { Text(stringResource(R.string.profile_proxy_placeholder)) },
						singleLine = true,
						modifier = Modifier.fillMaxWidth(),
						enabled = !isDownloading,
					)
					Text(
						text =
							when {
								effectiveConfiguredProxyUrl != null ->
									stringResource(
										R.string.profile_update_proxy_configured,
										effectiveConfiguredProxyUrl,
									)
								clashProxyUrl != null ->
									stringResource(
										R.string.profile_update_proxy_clash,
										clashProxyUrl,
									)
								else -> stringResource(R.string.profile_update_proxy_none)
							},
						style = MaterialTheme.typography.bodySmall,
						color =
							if (effectiveConfiguredProxyUrl != null || clashProxyUrl != null) {
								MaterialTheme.colorScheme.primary
							} else {
								MaterialTheme.colorScheme.onSurfaceVariant
							},
					)
				}
			},
			confirmButton = {
				TextButton(
					onClick = {
						vm.updateRemoteProfile(
							context,
							profile,
							updateUserAgent.value.takeIf { it.isNotBlank() },
							updateProxyUrl.value.takeIf { it.isNotBlank() },
						)
					},
					enabled = !isDownloading,
				) {
					if (isDownloading) {
						CircularProgressIndicator(
							modifier = Modifier.size(16.dp),
							strokeWidth = 2.dp,
						)
					} else {
						Text(stringResource(R.string.profile_update_config))
					}
				}
			},
			dismissButton = {
				TextButton(
					onClick = {
						dialog = null
					},
					enabled = !isDownloading,
				) {
					Text(stringResource(R.string.cancel))
				}
			},
		)
	}

	// Remote profile dialog
	if (dialog == ProfileDialog.Remote) {
		val remoteName = rememberSaveable { mutableStateOf("") }
		val remoteUrl = rememberSaveable { mutableStateOf("") }
		val remoteUserAgent = rememberSaveable { mutableStateOf("") }
		val remoteProxyUrl = rememberSaveable { mutableStateOf("") }
		val remoteAutoUpdate = rememberSaveable { mutableStateOf(false) }
		AlertDialog(
			onDismissRequest = {
				if (!isDownloading) {
					dialog = null
				}
			},
			title = { Text(stringResource(R.string.profile_add_remote)) },
			text = {
				Column(
					verticalArrangement = Arrangement.spacedBy(8.dp),
					modifier = Modifier.verticalScroll(rememberScrollState()),
				) {
					if (isDownloading) {
						Text(
							text = stringResource(R.string.profile_downloading),
							style = MaterialTheme.typography.bodyMedium,
							fontWeight = FontWeight.Bold,
							color = MaterialTheme.colorScheme.primary,
						)
						
						val progress = download.progress
						if (progress != null && progress.total > 0U) {
							// Determinate progress
							val percentage = (progress.downloaded.toFloat() / progress.total.toFloat())
							LinearProgressIndicator(
								progress = { percentage },
								modifier = Modifier.fillMaxWidth(),
							)
							Spacer(modifier = Modifier.height(4.dp))
							Row(
								modifier = Modifier.fillMaxWidth(),
								horizontalArrangement = Arrangement.SpaceBetween,
							) {
								Text(
									text = "${formatFileSize(progress.downloaded.toLong())} / ${formatFileSize(progress.total.toLong())}",
									style = MaterialTheme.typography.bodySmall,
									color = MaterialTheme.colorScheme.onSurfaceVariant,
								)
								Text(
									text = "${(percentage * 100).toInt()}%",
									style = MaterialTheme.typography.bodySmall,
									color = MaterialTheme.colorScheme.primary,
								)
							}
						} else {
							// Indeterminate progress
							LinearProgressIndicator(
								modifier = Modifier.fillMaxWidth(),
							)
						}
						Spacer(modifier = Modifier.height(8.dp))
					}
					
					OutlinedTextField(
						value = remoteName.value,
						onValueChange = { remoteName.value = it },
						label = { Text(stringResource(R.string.profile_config_name)) },
						placeholder = { Text(stringResource(R.string.profile_name_placeholder)) },
						singleLine = true,
						modifier = Modifier.fillMaxWidth(),
						enabled = !isDownloading,
					)
					OutlinedTextField(
						value = remoteUrl.value,
						onValueChange = { remoteUrl.value = it },
						label = { Text(stringResource(R.string.profile_subscription_url)) },
						placeholder = { Text(stringResource(R.string.profile_url_placeholder)) },
						singleLine = true,
						modifier = Modifier.fillMaxWidth(),
						enabled = !isDownloading,
					)
					OutlinedTextField(
						value = remoteUserAgent.value,
						onValueChange = { remoteUserAgent.value = it },
						label = { Text(stringResource(R.string.profile_ua_label)) },
						placeholder = { Text(stringResource(R.string.profile_ua_placeholder)) },
						singleLine = true,
						modifier = Modifier.fillMaxWidth(),
						enabled = !isDownloading,
					)
					OutlinedTextField(
						value = remoteProxyUrl.value,
						onValueChange = { remoteProxyUrl.value = it },
						label = { Text(stringResource(R.string.profile_proxy_label)) },
						placeholder = { Text(stringResource(R.string.profile_proxy_placeholder)) },
						singleLine = true,
						modifier = Modifier.fillMaxWidth(),
						enabled = !isDownloading,
					)
					Row(
						verticalAlignment = Alignment.CenterVertically,
						modifier =
							Modifier.clickable(enabled = !isDownloading) {
								remoteAutoUpdate.value = !remoteAutoUpdate.value
							},
					) {
						Icon(
							if (remoteAutoUpdate.value) Icons.Default.RadioButtonChecked else Icons.Default.RadioButtonUnchecked,
							contentDescription = null,
						)
						Spacer(modifier = Modifier.width(8.dp))
						Text(stringResource(R.string.profile_auto_update))
					}
				}
			},
			confirmButton = {
				TextButton(
					onClick = {
						if (remoteName.value.isNotBlank() && remoteUrl.value.isNotBlank()) {
							vm.addRemoteProfile(
								context,
								remoteName.value,
								remoteUrl.value,
								remoteAutoUpdate.value,
								remoteUserAgent.value.takeIf { it.isNotBlank() },
								remoteProxyUrl.value.takeIf { it.isNotBlank() },
							)
						}
					},
					enabled = remoteName.value.isNotBlank() && remoteUrl.value.isNotBlank() && !isDownloading,
				) {
					if (isDownloading) {
						CircularProgressIndicator(
							modifier = Modifier.size(16.dp),
							strokeWidth = 2.dp,
						)
					} else {
						Text(stringResource(R.string.confirm))
					}
				}
			},
			dismissButton = {
				TextButton(
					onClick = {
						dialog = null
					},
					enabled = !isDownloading,
				) {
					Text(stringResource(R.string.cancel))
				}
			},
		)
	}

	// Name input dialog
	(dialog as? ProfileDialog.Name)?.let { file ->
		val profileName = rememberSaveable(file.uri) { mutableStateOf("") }
		AlertDialog(
			onDismissRequest = {
				dialog = null
			},
			title = { Text(stringResource(R.string.profile_enter_config_name)) },
			text = {
				OutlinedTextField(
					value = profileName.value,
					onValueChange = { profileName.value = it },
					label = { Text(stringResource(R.string.profile_config_name)) },
					placeholder = { Text(file.name) },
					singleLine = true,
				)
			},
			confirmButton = {
				TextButton(
					onClick = {
						val name =
							profileName.value.ifBlank {
								file.name.substringBeforeLast('.')
							}
						if (vm.saveFileToAppDirectory(context, Uri.parse(file.uri), name) != null) dialog = null
					},
				) {
					Text(stringResource(R.string.confirm))
				}
			},
			dismissButton = {
				TextButton(
					onClick = {
						dialog = null
					},
				) {
					Text(stringResource(R.string.cancel))
				}
			},
		)
	}

	Scaffold(
		modifier = modifier,
		topBar = {
			TopAppBar(
				title = { Text(stringResource(R.string.profile_title)) },
				windowInsets = WindowInsets(),
				actions = {
					IconButton(onClick = { dialog = ProfileDialog.Info }) {
						Icon(
							imageVector = Icons.Filled.Info,
							contentDescription = stringResource(R.string.profile_compatibility_title),
						)
					}
				},
			)
		},
	) { padding ->
		Column(
			modifier =
				Modifier
					.fillMaxSize()
					.padding(padding)
					.verticalScroll(rememberScrollState())
					.padding(horizontal = 16.dp, vertical = 8.dp),
			verticalArrangement = Arrangement.spacedBy(16.dp),
		) {
			// Current Active Profile Card
			val active = vm.activeProfile
			if (active != null) {
				ActiveProfileCard(
					profile = active,
					onVerify = vm::verifyCurrentConfig,
					isVerifying = vm.verification == Verification.Checking,
					modifier = Modifier.fillMaxWidth(),
				)
			} else {
				Card(
					modifier = Modifier.fillMaxWidth(),
					shape = MaterialTheme.shapes.extraLarge,
					colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
				) {
					Column(
						modifier = Modifier.fillMaxWidth().padding(24.dp),
						horizontalAlignment = Alignment.CenterHorizontally,
					) {
						Icon(
							Icons.Default.FolderOpen,
							contentDescription = null,
							tint = MaterialTheme.colorScheme.outline,
							modifier = Modifier.size(48.dp),
						)
						Spacer(modifier = Modifier.height(8.dp))
						Text(
							text = stringResource(R.string.profile_no_active),
							style = MaterialTheme.typography.bodyMedium,
							color = MaterialTheme.colorScheme.onSurfaceVariant,
						)
					}
				}
			}

			FilledTonalButton(onClick = { dialog = ProfileDialog.Source(ProfileSource.Local) }, modifier = Modifier.fillMaxWidth()) {
				Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(20.dp))
				Spacer(modifier = Modifier.width(8.dp))
				Text(stringResource(R.string.profile_add))
			}

			(vm.verification as? Verification.Result)?.let { result ->
				VerificationResultCard(
					result = result,
					onDismiss = { vm.clearVerificationResult() },
					modifier = Modifier.fillMaxWidth(),
				)
			}

			// Profiles List
			if (vm.profiles.isNotEmpty()) {
				Text(
					text = stringResource(R.string.profile_all_profiles, vm.profiles.size),
					style = MaterialTheme.typography.titleMedium,
					fontWeight = FontWeight.Bold,
				)
			}

			// Display all profiles
			// Keyed by profile id: without a stable key each card's remembered state
			// (rename dialog text, open dropdown) follows the list position, so after
			// deleting or re-activating a profile the neighbouring card would show the
			// previous profile's name in its rename dialog.
			vm.profiles.forEach { profile ->
				key(profile.id) {
					ProfileCard(
						profile = profile,
						onSend = { openTransfer(profile) },
						onActivate = { vm.activateProfile(context, profile) },
						onDelete = { vm.deleteProfile(context, profile) },
						onRename = { newName -> vm.renameProfile(context, profile, newName) },
						onUpdate =
							if (profile.type == ProfileType.REMOTE) {
								{
									dialog = ProfileDialog.Update(profile.id)
								}
							} else {
								null
							},
						modifier = Modifier.fillMaxWidth(),
					)
				}
			}
		}
	}
}

private sealed interface ProfileDialog : Serializable {
	data class Source(
		val choice: ProfileSource,
	) : ProfileDialog

	data class Name(
		val uri: String,
		val name: String,
	) : ProfileDialog

	data object Remote : ProfileDialog

	data class Update(
		val id: String,
	) : ProfileDialog

	data object Info : ProfileDialog
}

private enum class ProfileSource(
	val label: Int,
	val description: Int,
	val icon: ImageVector,
) {
	Local(R.string.profile_local_config, R.string.profile_local_description, Icons.Default.FolderOpen),
	Remote(R.string.profile_remote_config, R.string.profile_remote_description, Icons.Default.CloudDownload),
	LocalSend(R.string.lan_receive, R.string.profile_receive_description, Icons.Default.Download),
}

@Composable
private fun AddProfileDialog(
	source: ProfileSource,
	onSelect: (ProfileSource) -> Unit,
	onDismiss: () -> Unit,
	onContinue: () -> Unit,
) {
	AlertDialog(
		onDismissRequest = onDismiss,
		title = { Text(stringResource(R.string.profile_add)) },
		text = {
			Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
				Column(modifier = Modifier.selectableGroup()) {
					ProfileSource.entries.forEach { option ->
						val selected = option == source
						Row(
							modifier =
								Modifier
									.fillMaxWidth()
									.selectable(selected = selected, role = Role.RadioButton, onClick = { onSelect(option) })
									.heightIn(min = 48.dp),
							horizontalArrangement = Arrangement.spacedBy(12.dp),
							verticalAlignment = Alignment.CenterVertically,
						) {
							Icon(option.icon, contentDescription = null, modifier = Modifier.size(20.dp))
							Text(stringResource(option.label), modifier = Modifier.weight(1f))
							RadioButton(selected = selected, onClick = null)
						}
					}
				}
				Spacer(modifier = Modifier.height(12.dp))
				Text(
					text = stringResource(source.description),
					modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
					style = MaterialTheme.typography.bodyMedium,
					color = MaterialTheme.colorScheme.onSurfaceVariant,
				)
			}
		},
		confirmButton = {
			TextButton(onClick = onContinue) { Text(stringResource(R.string.profile_next)) }
		},
		dismissButton = {
			TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
		},
	)
}
