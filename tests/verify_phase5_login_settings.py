"""Source-level checks; Compose compilation and device checks remain separate."""
import unittest
from pathlib import Path
UI = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/altamam/app/ui'

class LoginSettingsDesign(unittest.TestCase):
    def test_login_ime_and_concealment(self):
        s = (UI/'LoginActivity.kt').read_text()
        self.assertIn('passwordRevealed = false', s.split('override fun onPause()',1)[1].split('private fun enterMain',1)[0])
        for token in ('ImeAction.Next', 'FocusDirection.Next', 'ImeAction.Done', 'if (!busy && !setup)', 'focusManager.clearFocus(); login()', 'FLAG_SECURE', 'isSaveEnabled = false'):
            self.assertIn(token, s)
        self.assertNotIn('نظام محلي • آمن', s)
    def test_activity_password_property_avoids_android_visibility_setter(self):
        s = (UI/'LoginActivity.kt').read_text()
        # Activity.setVisible(boolean) is inherited; a delegated property named
        # visible generates the same JVM setter, even when declared private.
        self.assertNotRegex(s, r'\b(?:var|val)\s+`?visible`?\b')
        self.assertNotRegex(s, r'\bfun\s+setVisible\s*\(')
        self.assertIn('private var passwordRevealed by mutableStateOf(false)', s)
        self.assertIn('if (passwordRevealed) VisualTransformation.None else PasswordVisualTransformation()', s)
        self.assertIn('passwordRevealed = !passwordRevealed', s)
        self.assertIn('onClick = { passwordRevealed = false; login() }', s)
        self.assertIn('if (!busy && !setup) { passwordRevealed = false; focusManager.clearFocus(); login() }', s)
    def test_dialogs_scroll_and_secure(self):
        for file, function in [('LoginActivity.kt','RootSetupDialog'), ('SettingsFragment.kt','ChangePasswordDialog')]:
            s = (UI/file).read_text().split('private fun '+function,1)[1]
            for token in ('SecureFlagPolicy.SecureOn', 'heightIn(max = TamamDesignTokens.dialogTextMaxHeight).verticalScroll(rememberScrollState())', 'PasswordVisualTransformation()'):
                self.assertIn(token,s)
            for action in ('confirmButton = {', 'dismissButton = {'):
                self.assertIn('heightIn(min = TamamDesignTokens.actionMinHeight)', s.split(action,1)[1].split('Text(',1)[0])
    def test_settings_draft_ui(self):
        s = (UI/'SettingsFragment.kt').read_text()
        for token in ('isError = state.leadMinutes == null', 'state.hasUnsavedChanges', 'model.discardDraft(ownerNow())', 'تغييرات غير محفوظة', 'else saveSettings()'):
            self.assertIn(token,s)
        self.assertIn('enabled = !saving',s.split('model.discardDraft(ownerNow())',1)[1].split('Text(',1)[0])

if __name__ == '__main__': unittest.main()
