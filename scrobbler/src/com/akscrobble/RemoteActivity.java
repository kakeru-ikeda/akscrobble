package com.akscrobble;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import com.akscrobble.core.PairingCode;
import com.akscrobble.core.Strings;

import java.util.List;
import java.util.Set;

/** Remote settings: enable, pairing code, paired clients and permissions. */
public final class RemoteActivity extends Activity {
    private final Handler handler = new Handler();
    private Switch enabledToggle;
    private boolean changingToggle;
    private TextView codeView;
    private TextView expiresView;
    private Ui.Row regenerateRow;
    private Ui.Row addressRow;
    private LinearLayout connections;
    private String renderedClients;
    private Ui.Row darRow;
    private TextView darAction;
    private Ui.Row batteryRow;
    private TextView batteryAction;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            update();
            handler.postDelayed(this, 1000L);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle(Ui.s(this, Strings.REMOTE_SETTINGS));
        Ui.Screen screen = Ui.screen(this, Ui.s(this, Strings.REMOTE_SETTINGS),
                Ui.backLink(this), true);

        LinearLayout enableList = Ui.list(this);
        enabledToggle = Ui.toggle(this, false);
        Ui.addRow(enableList, Ui.row(this, Ui.s(this, Strings.REMOTE_ENABLE), null,
                null, enabledToggle, null).view);
        enabledToggle.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton button, boolean checked) {
                if (changingToggle) return;
                AppActions.setRemoteEnabled(RemoteActivity.this, checked);
                update();
            }
        });
        screen.body.addView(enableList);

        addPairingSection(screen.body);
        addConnectionSection(screen.body);
        addPermissionSection(screen.body);
    }

    @Override protected void onResume() {
        super.onResume();
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(tick);
        super.onPause();
    }

    private void addPairingSection(LinearLayout body) {
        body.addView(Ui.section(this, Ui.s(this, Strings.REMOTE_SEC_PAIRING)));
        LinearLayout list = Ui.list(this);
        LinearLayout codeBox = new LinearLayout(this);
        codeBox.setOrientation(LinearLayout.VERTICAL);
        codeBox.setPadding(Ui.dp(this, 14), Ui.dp(this, 18), Ui.dp(this, 14), Ui.dp(this, 14));
        codeView = Ui.text(this, "", 40, Ui.FG);
        codeView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        codeView.setLetterSpacing(0.08f);
        codeView.setGravity(Gravity.CENTER);
        codeBox.addView(codeView);
        expiresView = Ui.text(this, "", 12, Ui.MUTED);
        expiresView.setGravity(Gravity.CENTER);
        codeBox.addView(expiresView);
        Ui.addRow(list, codeBox);
        regenerateRow = Ui.row(this, Ui.s(this, Strings.REMOTE_REGENERATE), null, null, null,
                new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        RemotePairing.regenerate();
                        update();
                    }
                });
        Ui.addRow(list, regenerateRow.view);
        body.addView(list);
    }

    private void addConnectionSection(LinearLayout body) {
        body.addView(Ui.section(this, Ui.s(this, Strings.REMOTE_SEC_CONNECTION)));
        connections = Ui.list(this);
        addressRow = Ui.row(this, Ui.s(this, Strings.REMOTE_ADDRESS), " ", null, null, null);
        body.addView(connections);
    }

    private void addPermissionSection(LinearLayout body) {
        body.addView(Ui.section(this, Ui.s(this, Strings.REMOTE_SEC_PERMISSIONS)));
        LinearLayout list = Ui.list(this);
        darAction = action(Strings.REMOTE_ALLOW, new View.OnClickListener() {
            @Override public void onClick(View view) {
                showResult(AppActions.requestWriteSettings(RemoteActivity.this));
            }
        });
        darRow = Ui.row(this, Ui.s(this, Strings.REMOTE_DAR_CONTROL), " ", null,
                darAction, null);
        Ui.addRow(list, darRow.view);
        batteryAction = action(Strings.REMOTE_EXCLUDE, new View.OnClickListener() {
            @Override public void onClick(View view) {
                showResult(AppActions.requestBatteryExemption(RemoteActivity.this));
            }
        });
        batteryRow = Ui.row(this, Ui.s(this, Strings.REMOTE_BATTERY), " ", null,
                batteryAction, null);
        Ui.addRow(list, batteryRow.view);
        body.addView(list);
    }

    private TextView action(String key, View.OnClickListener listener) {
        TextView view = Ui.text(this, Ui.s(this, key), 13, Ui.FG);
        view.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), 0, Ui.dp(this, 8));
        view.setOnClickListener(listener);
        return view;
    }

    private void update() {
        boolean enabled = new Prefs(this).getBoolean(Prefs.REMOTE_ENABLED);
        if (enabledToggle.isChecked() != enabled) {
            changingToggle = true;
            enabledToggle.setChecked(enabled);
            changingToggle = false;
        }
        Ui.tintToggle(enabledToggle, enabled);

        // No code exists while Remote is off.
        codeView.setText(enabled ? PairingCode.grouped(RemotePairing.code()) : "--- ---");
        codeView.setTextColor(enabled ? Ui.FG : Ui.OFF);
        expiresView.setText(enabled ? Ui.s(this, Strings.REMOTE_EXPIRES,
                PairingCode.countdown(RemotePairing.remainingMs()))
                : Ui.s(this, Strings.REMOTE_OFF));
        regenerateRow.view.setEnabled(enabled);
        regenerateRow.view.setAlpha(enabled ? 1f : 0.4f);

        updateConnections(enabled);

        boolean canWrite = AppActions.canWriteSettings(this);
        darRow.subtitle.setText(Ui.s(this, canWrite
                ? Strings.REMOTE_WRITE_GRANTED : Strings.REMOTE_WRITE_NOT_GRANTED));
        darAction.setVisibility(canWrite ? View.GONE : View.VISIBLE);
        boolean exempt = AppActions.isBatteryExempt(this);
        batteryRow.subtitle.setText(Ui.s(this, exempt
                ? Strings.REMOTE_EXCLUDED : Strings.REMOTE_NOT_EXCLUDED));
        batteryAction.setVisibility(exempt ? View.GONE : View.VISIBLE);
    }

    private void updateConnections(boolean enabled) {
        RemoteServer server = RemoteServer.active();
        addressRow.subtitle.setText(server != null
                ? RemoteServer.localIpv4() + ":" + server.port()
                : Ui.s(this, enabled ? Strings.REMOTE_NOT_LISTENING : Strings.REMOTE_OFF));

        List<String> clients = RemotePairing.clients(this);
        Set<String> live = RemoteServer.connectedClients();
        // Rebuild only on change so a tick never swallows a tap.
        String signature = clients + "|" + live;
        if (signature.equals(renderedClients)) return;
        renderedClients = signature;
        connections.removeAllViews();
        Ui.addRow(connections, addressRow.view);
        for (final String client : clients) {
            TextView disconnect = action(Strings.REMOTE_DISCONNECT, new View.OnClickListener() {
                @Override public void onClick(View view) {
                    RemoteServer.revokeClient(RemoteActivity.this, client);
                    update();
                }
            });
            Ui.Row row = Ui.row(this, client, " ", null, disconnect, null);
            boolean connected = live.contains(client);
            Ui.setStatus(row.subtitle, Ui.s(this, connected
                    ? Strings.SRC_CONNECTED : Strings.SRC_DISCONNECTED),
                    connected ? Ui.OK : Ui.OFF);
            Ui.addRow(connections, row.view);
        }
    }

    private void showResult(String message) {
        if (message == null) return;
        new AlertDialog.Builder(this).setMessage(message)
                .setPositiveButton(android.R.string.ok, null).show();
    }
}
