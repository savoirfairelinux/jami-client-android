/*
 *  Copyright (C) 2004-2025 Savoir-faire Linux Inc.
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package cx.ring.client

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.KeyEvent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import cx.ring.R
import cx.ring.application.JamiApplication
import cx.ring.databinding.ActivityConversationBinding
import cx.ring.fragments.ConversationFragment
import cx.ring.services.NotificationServiceImpl
import cx.ring.utils.ContentUri
import cx.ring.utils.ConversationPath
import cx.ring.utils.DeviceUtils
import cx.ring.utils.ShareIntentHandler
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class ConversationActivity : AppCompatActivity() {
    @Inject lateinit var shareIntentHandler: ShareIntentHandler
    private var mConversationFragment: ConversationFragment? = null
    private lateinit var conversationPath: ConversationPath

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val intent = intent
        val action = intent?.action
        val path: ConversationPath? = when {
            savedInstanceState != null -> ConversationPath.fromBundle(savedInstanceState)
                ?: intent?.let(ConversationPath::fromIntent)
            intent != null -> ConversationPath.fromIntent(intent)
            else -> null
        }
        if (path == null) {
            finish()
            return
        }
        conversationPath = path

        val isBubble = getIntent().getBooleanExtra(NotificationServiceImpl.EXTRA_BUBBLE, false)
        JamiApplication.instance?.startDaemon(this)
        val safeShareIntent = if (savedInstanceState == null && intent != null &&
            (Intent.ACTION_SEND == action || Intent.ACTION_SEND_MULTIPLE == action)
        ) {
            ContentUri.sanitizeShareIntent(this, intent)
        } else null
        val showMap = savedInstanceState == null && Intent.ACTION_VIEW == action &&
            intent.getBooleanExtra(ConversationFragment.EXTRA_SHOW_MAP, false)
        if (safeShareIntent != null) {
            shareIntentHandler.handleIntent(path, safeShareIntent)
        }
        val binding = ActivityConversationBinding.inflate(layoutInflater)
        setContentView(binding.root)
        mConversationFragment = supportFragmentManager
            .findFragmentById(R.id.main_frame) as? ConversationFragment
        if (mConversationFragment == null) {
            mConversationFragment = ConversationFragment().apply {
                arguments = path.toBundle().apply {
                    putBoolean(NotificationServiceImpl.EXTRA_BUBBLE, isBubble)
                    if (showMap) putBoolean(ConversationFragment.EXTRA_SHOW_MAP, true)
                }
            }
            supportFragmentManager.beginTransaction()
                .replace(R.id.main_frame, mConversationFragment!!, null)
                .commitNow()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        if (!DeviceUtils.isTablet(this)) {
            if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                WindowCompat.setDecorFitsSystemWindows(window, true)
            } else {
                WindowCompat.setDecorFitsSystemWindows(window, false)
            }
        }
        super.onConfigurationChanged(newConfig)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val path = ConversationPath.fromIntent(intent) ?: conversationPath
        val action = intent.action
        val safeShareIntent = if (Intent.ACTION_SEND == action || Intent.ACTION_SEND_MULTIPLE == action) {
            ContentUri.sanitizeShareIntent(this, intent)
        } else null
        val showMap = Intent.ACTION_VIEW == action &&
            intent.getBooleanExtra(ConversationFragment.EXTRA_SHOW_MAP, false)
        val existing = mConversationFragment
        if (path != conversationPath || existing == null || !existing.isAdded) {
            conversationPath = path
            if (safeShareIntent != null) {
                shareIntentHandler.handleIntent(path, safeShareIntent)
            }
            mConversationFragment = ConversationFragment().apply {
                arguments = path.toBundle().apply {
                    putBoolean(
                        NotificationServiceImpl.EXTRA_BUBBLE,
                        intent.getBooleanExtra(NotificationServiceImpl.EXTRA_BUBBLE, false)
                    )
                    if (showMap) putBoolean(ConversationFragment.EXTRA_SHOW_MAP, true)
                }
            }
            supportFragmentManager.beginTransaction()
                .replace(R.id.main_frame, mConversationFragment!!, null)
                .commitNow()
        } else {
            if (safeShareIntent != null) existing.handleShareIntent(safeShareIntent)
            if (showMap) existing.requestShowMap()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        conversationPath.toBundle(outState)
        super.onSaveInstanceState(outState)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.isCtrlPressed) {
            if (event.keyCode == KeyEvent.KEYCODE_ENTER) {
                mConversationFragment?.sendMessageText()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
}