$mp = 'c:\x176\android\app\src\com\x176\engine\MainActivity.java'
$t = [IO.File]::ReadAllText($mp, [Text.Encoding]::UTF8)

$t = $t.Replace(
  '        findViewById(R.id.btn_export).setOnClickListener(v -> exportReport());',
  '        findViewById(R.id.btn_export).setOnClickListener(v -> exportReport());' + "`n" +
  '        View cfg = findViewById(R.id.btn_config);' + "`n" +
  '        if (cfg != null) {' + "`n" +
  '            cfg.setOnClickListener(v -> exportConfig());' + "`n" +
  '            cfg.setOnLongClickListener(v -> { importConfig(); return true; });' + "`n" +
  '        }')

$t = $t.Replace('    private static final int REQ_IMPORT = 7001;',
  '    private static final int REQ_IMPORT = 7001;' + "`n" + '    private static final int REQ_CONFIG = 7002;')

$t = $t.Replace('        } else if ("start".equals(s)) {',
  '        } else if ("apply_preset".equals(s)) {' + "`n" +
  '            final String pn = it.getStringExtra("x176_preset");' + "`n" +
  '            ui.postDelayed(() -> {' + "`n" +
  '                PresetStore.Preset p = pn == null ? null : PresetStore.get(this).byName(pn);' + "`n" +
  '                if (p == null) { heroPill.setText(R.string.preset_missing); return; }' + "`n" +
  '                prefs.edit().putString("preset_name", p.name).apply();' + "`n" +
  '                if (gainBar != null) gainBar.setProgress(p.gain);' + "`n" +
  '                if (delayBar != null) delayBar.setProgress(p.delay);' + "`n" +
  '                if (mixBar != null) mixBar.setProgress(p.mix);' + "`n" +
  '                presetSwitches++;' + "`n" +
  '                paintChips();' + "`n" +
  '            }, 300);' + "`n" +
  '        } else if ("start".equals(s)) {')

$add = @'
    // ---------------------------------------------------------------- 配置导入导出

    private void exportConfig() {
        final View root = findViewById(R.id.btn_config);
        try {
            java.io.File dir = new java.io.File(getCacheDir(), "reports");
            if (!dir.exists() && !dir.mkdirs()) throw new java.io.IOException("无法创建目录");
            String name = "x176-config-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm",
                    java.util.Locale.US).format(new java.util.Date()) + ".json";
            java.io.File f = new java.io.File(dir, name);

            org.json.JSONObject rootJson = new org.json.JSONObject();
            rootJson.put("version", appVersion);
            rootJson.put("theme", Themes.current(this));
            rootJson.put("haptic_level", prefs.getInt("haptic_level", Haptics.NORMAL));
            rootJson.put("gain", gainBar == null ? 0 : gainBar.getProgress());
            rootJson.put("delay", delayBar == null ? 0 : delayBar.getProgress());
            rootJson.put("mix", mixBar == null ? 100 : mixBar.getProgress());
            rootJson.putOpt("current_preset", prefs.getString("preset_name", null));
            org.json.JSONArray arr = new org.json.JSONArray();
            for (PresetStore.Preset p : PresetStore.get(this).list()) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("name", p.name);
                o.put("gain", p.gain);
                o.put("delay", p.delay);
                o.put("mix", p.mix);
                o.put("builtin", p.builtin);
                arr.put(o);
            }
            rootJson.put("presets", arr);

            try (java.io.FileOutputStream os = new java.io.FileOutputStream(f)) {
                os.write(rootJson.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }

            android.net.Uri uri = ReportProvider.uriFor(f, "reports");
            android.content.Intent send = new android.content.Intent(android.content.Intent.ACTION_SEND);
            send.setType("application/json");
            send.putExtra(android.content.Intent.EXTRA_STREAM, uri);
            send.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (send.resolveActivity(getPackageManager()) != null) {
                startActivity(android.content.Intent.createChooser(send, getString(R.string.config_share)));
            }
            heroPill.setText(R.string.config_exported);
            Haptics.settle(root);
        } catch (Throwable e) {
            Haptics.reject(root);
            heroPill.setText(getString(R.string.config_fail, String.valueOf(e.getMessage())));
        }
        ui.postDelayed(() -> heroPill.setText(versionTag()), 3000);
    }

    private void importConfig() {
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        try {
            startActivityForResult(i, REQ_CONFIG);
        } catch (Throwable t) {
            Haptics.reject(findViewById(R.id.btn_config));
            heroPill.setText(getString(R.string.config_fail, "无文件选择器"));
        }
    }

    private void applyConfig(String json) {
        int ok = 0, skip = 0;
        try {
            org.json.JSONObject o = new org.json.JSONObject(json);
            int hlv = o.optInt("haptic_level", prefs.getInt("haptic_level", Haptics.NORMAL));
            prefs.edit().putInt("haptic_level", hlv < 0 ? 0 : (hlv > 2 ? 2 : hlv)).apply();

            int g = o.optInt("gain", -1), d = o.optInt("delay", -1), m = o.optInt("mix", -1);
            if (g >= 0) gainBar.setProgress(Math.min(24, g));
            if (d >= 0) delayBar.setProgress(Math.min(300, d));
            if (m >= 0) mixBar.setProgress(Math.min(100, m));

            PresetStore store = PresetStore.get(this);
            org.json.JSONArray arr = o.optJSONArray("presets");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    try {
                        org.json.JSONObject e = arr.getJSONObject(i);
                        String n = e.optString("name", "");
                        if (n.isEmpty()) { skip++; continue; }
                        boolean builtin = e.optBoolean("builtin", false);
                        if (store.save(new PresetStore.Preset(n, e.optInt("gain"),
                                e.optInt("delay"), e.optInt("mix"), builtin))) ok++;
                        else skip++;
                    } catch (Throwable bad) {
                        skip++;
                    }
                }
            }
            String cp = o.optString("current_preset", "");
            if (!cp.isEmpty() && store.byName(cp) != null) {
                prefs.edit().putString("preset_name", cp).apply();
            }
            buildChips();
            heroPill.setText(getString(R.string.config_imported, ok, skip));

            int theme = o.optInt("theme", Themes.current(this));
            if (theme != Themes.current(this)) Themes.set(this, theme);
        } catch (Throwable e) {
            Haptics.reject(findViewById(R.id.btn_config));
            heroPill.setText(getString(R.string.config_fail, String.valueOf(e.getMessage())));
            ui.postDelayed(() -> heroPill.setText(versionTag()), 3000);
            return;
        }
        Haptics.settle(findViewById(R.id.btn_config));
        ui.postDelayed(() -> heroPill.setText(versionTag()), 3000);
    }

    /** 动态快捷方式：只保留一条「应用 <预设>」。 */
    private void updateShortcut(String presetName) {
        if (android.os.Build.VERSION.SDK_INT < 26 || presetName == null) return;
        try {
            android.content.pm.ShortcutManager sm =
                    getSystemService(android.content.pm.ShortcutManager.class);
            if (sm == null) return;
            android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.EMPTY, this, MainActivity.class);
            it.putExtra("x176_shortcut", "apply_preset");
            it.putExtra("x176_preset", presetName);
            String label = getString(R.string.sc_apply_short, presetName);
            if (label.length() > 10) label = label.substring(0, 10);
            android.content.pm.ShortcutInfo si =
                    new android.content.pm.ShortcutInfo.Builder(this, "apply_preset")
                            .setShortLabel(label)
                            .setLongLabel(getString(R.string.sc_apply_short, presetName))
                            .setIcon(android.graphics.drawable.Icon.createWithResource(this,
                                    R.drawable.ic_launcher_foreground))
                            .setIntent(it)
                            .build();
            sm.setDynamicShortcuts(java.util.Collections.singletonList(si));
        } catch (Throwable ignored) {
        }
    }

'@ -replace "`r`n", "`n"

if (-not $t.Contains('private void exportConfig')) { $t = $t.Replace('    private void exportReport() {', $add + '    private void exportReport() {') }
$t = $t.Replace('        animateParams(ps.gain, ps.delay, ps.mix);',
  '        animateParams(ps.gain, ps.delay, ps.mix);' + "`n" + '        updateShortcut(ps.name);')

# 导入结果回传
$t = $t.Replace('        if (req == REQ_IMPORT) {',
  '        if (req == REQ_CONFIG) {' + "`n" +
  '            if (resultCode != RESULT_OK || data == null || data.getData() == null) return;' + "`n" +
  '            try (java.io.InputStream is = getContentResolver().openInputStream(data.getData())) {' + "`n" +
  '                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();' + "`n" +
  '                byte[] buf = new byte[8192];' + "`n" +
  '                int n;' + "`n" +
  '                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);' + "`n" +
  '                applyConfig(new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));' + "`n" +
  '            } catch (Throwable e) {' + "`n" +
  '                Haptics.reject(findViewById(R.id.btn_config));' + "`n" +
  '                heroPill.setText(getString(R.string.config_fail, String.valueOf(e.getMessage())));' + "`n" +
  '            }' + "`n" +
  '            return;' + "`n" +
  '        }' + "`n`n" +
  '        if (req == REQ_IMPORT) {')

[IO.File]::WriteAllText($mp, $t, (New-Object Text.UTF8Encoding($false)))
'CFG PATCH OK'
