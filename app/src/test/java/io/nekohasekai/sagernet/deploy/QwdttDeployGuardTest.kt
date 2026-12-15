package app.rawline.mobile.deploy

import org.junit.Assert.*
import org.junit.Test

/** The guard scripts are the desktop's, character for character in what they do; the shell runs are tested there. */
class QwdttDeployGuardTest {
    @Test fun foreignProbeAnswerIsParsedStrictly() {
        assertEquals(true, DeployProtocol.qwdttForeign("x\nQWDTT_FOREIGN=1\n"))
        assertEquals(false, DeployProtocol.qwdttForeign("QWDTT_FOREIGN=0"))
        assertNull(DeployProtocol.qwdttForeign("sudo: a password is required"))
        assertTrue(DeployProtocol.qwdttForeignProbe("/tmp/root'x").startsWith("p='/tmp/root'\"'\"'x'\n"))
    }
    @Test fun guardedInstallKeepsTheOldServerUntilTheNewOneConfirms() {
        val script = DeployProtocol.qwdttGuardedInstall("env A=1 bash /tmp/deploy.sh install")
        assertTrue(script.contains("env A=1 bash /tmp/deploy.sh install 2>&1 | tee \"\$log\""))
        assertTrue(script.indexOf("cp -p \"\$bin\" \"\$keep/wdtt-server\"") < script.indexOf("/tmp/deploy.sh install"))
        assertTrue(script.contains("grep -q WDTT_DEPLOY_OK"))
        assertTrue(DeployProtocol.qwdttInstallFailure(1, "WDTT_RESTORED=1").contains("восстановлен"))
        assertTrue(DeployProtocol.qwdttInstallFailure(70, "WDTT_BACKUP_FAILED=1").contains("не начиналась"))
    }
}
