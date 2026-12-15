package app.rawline.mobile.deploy

object DeployProtocol {
    fun safeQwdttServer(bytes: ByteArray): Boolean {
        val text=String(bytes,Charsets.ISO_8859_1)
        return !text.contains("/etc/wireguard") && (!text.contains("wg0") || text.contains("wdtt0"))
    }
    fun progress(kind: String,line: String): Pair<Int,String>? {
        val prefix=if(kind=="qwdtt" || kind=="wdttplus") "WDTT_PROGRESS" else if(kind=="csqtt") "CSQTT_PROGRESS" else if(kind=="mrtt") "MRTT_PROGRESS" else return null
        val parts=line.trim().split('|',limit=3)
        if(parts.size!=3 || parts[0]!=prefix) return null
        val value=parts[1].toDoubleOrNull() ?: return null
        if(!value.isFinite() || value !in 0.0..1.0) return null
        return (value*100).toInt().coerceIn(0,99) to parts[2]
    }
    fun quote(value: String) = "'"+value.replace("'","'\"'\"'")+"'"

    /**
     * WDTT Plus's markPreservedAndroidData: lets deploy.sh preserve data that has no service or server beside it.
     * Each check is wrapped: set -e ignores a failure left of &&, so the original marks even without wg-keys.dat.
     */
    const val WDTT_PLUS_MARK_PRESERVED = "set -e; " +
        "{ [ -d /etc/wdtt ] && [ ! -L /etc/wdtt ]; } || exit 1; " +
        "{ [ -f /etc/wdtt/passwords.json ] && [ ! -L /etc/wdtt/passwords.json ]; } || exit 1; " +
        "{ [ -f /etc/wdtt/wg-keys.dat ] && [ ! -L /etc/wdtt/wg-keys.dat ]; } || exit 1; " +
        "printf '%s\\n' 'Preserved by WDTT Plus Android deploy' > /etc/wdtt/.android-deploy-preserved.new; " +
        "chmod 600 /etc/wdtt/.android-deploy-preserved.new; " +
        "mv -f /etc/wdtt/.android-deploy-preserved.new /etc/wdtt/.android-deploy-preserved; " +
        "echo WDTT_PRESERVED_MARKER=ready"
    /**
     * Desktop qwdttForeignInstallProbe: WDTT Plus's own markers on the paths qWDTT's deploy.sh cleans (its server-installer's
     * ownership file, the unit its deploy writes, the marker of its kept data). A qWDTT install or removal stops on them.
     */
    fun qwdttForeignProbe(prefix: String = ""): String = "p="+quote(prefix.trimEnd('/'))+"\nunit=\"\$p/etc/systemd/system/wdtt.service\"\nif [ -e \"\$p/var/lib/wdtt-server-installer/ownership\" ] || [ -L \"\$p/var/lib/wdtt-server-installer/ownership\" ] ||\n   [ -e \"\$p/etc/wdtt/.android-deploy-preserved\" ] || [ -L \"\$p/etc/wdtt/.android-deploy-preserved\" ] ||\n   { [ -f \"\$unit\" ] && grep -Eq '^# (Managed by WDTT Plus|WDTT deploy compatibility:)' \"\$unit\"; }; then\n  printf 'QWDTT_FOREIGN=1\\n'\nelse\n  printf 'QWDTT_FOREIGN=0\\n'\nfi"
    fun qwdttForeign(output: String): Boolean? = Regex("""(?m)^QWDTT_FOREIGN=([01])\s*$""").find(output)?.groupValues?.get(1)?.let { it == "1" }
    const val QWDTT_FOREIGN_REFUSAL = "На сервере установлен WDTT Plus или хранятся его ключи: установщик qWDTT использует те же файлы и удалил бы их. " +
        "Выберите другой VPS или сначала удалите WDTT Plus из Rawline, сохранив резервную копию"

    /**
     * Desktop qwdttGuardedInstall: qWDTT's deploy.sh stops and deletes the running server before the new one is ready, so
     * the old unit, binary and /etc/wdtt are copied first and put back (and started) unless WDTT_DEPLOY_OK appears.
     */
    fun qwdttGuardedInstall(installer: String, prefix: String = ""): String = "set -u\np="+quote(prefix.trimEnd('/'))+"\nunit=\"\$p/etc/systemd/system/wdtt.service\"; bin=\"\$p/usr/local/bin/wdtt-server\"; conf=\"\$p/etc/wdtt\"\nkeep=\"\$p/var/backups/rawline-qwdtt\"; log=\"\$keep.log\"\nhad=0\nif [ -f \"\$unit\" ] && [ ! -L \"\$unit\" ] && [ -f \"\$bin\" ] && [ ! -L \"\$bin\" ]; then\n  rm -rf \"\$keep\" && mkdir -p \"\$keep\" && chmod 700 \"\$keep\" &&\n    cp -p \"\$unit\" \"\$keep/wdtt.service\" && cp -p \"\$bin\" \"\$keep/wdtt-server\" &&\n    { [ ! -d \"\$conf\" ] || cp -a \"\$conf\" \"\$keep/wdtt\"; } || { echo 'WDTT_BACKUP_FAILED=1'; exit 70; }\n  had=1\nfi\n"+installer+" 2>&1 | tee \"\$log\"\nrc=\${PIPESTATUS[0]}\nif [ \"\$rc\" = 0 ] && grep -q WDTT_DEPLOY_OK \"\$log\"; then\n  rm -rf \"\$keep\" \"\$log\"\n  exit 0\nfi\nrm -f \"\$log\"\nif [ \"\$had\" = 1 ]; then\n  systemctl stop wdtt >/dev/null 2>&1 || true\n  rm -rf \"\$conf\" && { [ ! -d \"\$keep/wdtt\" ] || cp -a \"\$keep/wdtt\" \"\$conf\"; } &&\n    mkdir -p \"\$(dirname \"\$bin\")\" && cp -p \"\$keep/wdtt-server\" \"\$bin\" && cp -p \"\$keep/wdtt.service\" \"\$unit\" &&\n    systemctl daemon-reload && systemctl enable --now wdtt >/dev/null 2>&1 &&\n    { rm -rf \"\$keep\"; echo 'WDTT_RESTORED=1'; } || echo 'WDTT_RESTORED=0'\nfi\nexit 1"
    fun qwdttInstallFailure(exit: Int, output: String): String = when {
        output.contains("WDTT_BACKUP_FAILED=1") -> "Не удалось сохранить копию работающего сервера qWDTT. Установка не начиналась, сервис не изменён"
        output.contains("WDTT_RESTORED=1") -> "Установка новой версии qWDTT не удалась (код $exit); прежний сервер восстановлен и запущен"
        output.contains("WDTT_RESTORED=0") -> "Установка qWDTT не удалась (код $exit), и прежний сервер не запустился. Копия осталась в /var/backups/rawline-qwdtt"
        else -> "Установщик завершился с кодом $exit"
    }
    fun wdttPlusMarked(output: String) = Regex("""(?m)^WDTT_PRESERVED_MARKER=ready\s*$""").containsMatchIn(output)
    fun successful(kind: String,exit: Int,output: String): Boolean = exit == 0 && when(kind) {
        "qwdtt" -> output.contains("WDTT_DEPLOY_OK") && Regex("WDTT_ADMIN_PIN\\|(sha256/[A-Za-z0-9+/=]+)").containsMatchIn(output)
        "csqtt" -> output.lineSequence().any { it.trim()=="CSQTT_DEPLOY_OK" }
        "mrtt" -> output.lineSequence().any { it.trim()=="MRTT_DEPLOY_OK" }
        "wdttplus" -> Regex("""(?m)^WDTT_INSTALL_RESULT=success\s*$""").containsMatchIn(output)
        else -> false
    }
}
