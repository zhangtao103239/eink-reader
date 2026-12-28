package dev.zht.einkreader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.Locale;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

/** 共用设置面板（书架 / 阅读页），改动即时生效并持久化；字体选择器带中文预览 */
final class SettingsPanel {
    interface Callback {
        void changed();
        void pickFont();
    }

    static final int TOGGLE_COUNT = 7;

    private static final String PREVIEW_TEXT = "永字八法 中文阅读 天地玄黄 123";

    static final class Panel {
        Activity act;
        Callback cb;
        FrameLayout root;
        View view;
        TextView fontLabel;
        EditText ttsKeyEdit;
        EditText ttsKeyDsEdit;
        TextView ttsProviderBtn;
        View pickerView;

        void refreshTtsKey() {
            if (ttsKeyEdit != null) ttsKeyEdit.setText(Prefs.ttsKey());
            if (ttsKeyDsEdit != null) ttsKeyDsEdit.setText(Prefs.ttsKeyDeepSeek());
            if (ttsProviderBtn != null) ttsProviderBtn.setText(ttsProviderLabel());
        }

        void refreshFont(Context c) {
            if (fontLabel != null) fontLabel.setText("当前字体：" + Fonts.labelOf(c, Prefs.fontKey()));
        }

        void hidePicker() {
            if (pickerView != null) pickerView.setVisibility(View.GONE);
        }

        boolean isPickerVisible() {
            return pickerView != null && pickerView.getVisibility() == View.VISIBLE;
        }

        /** 导入字体完成后调用：若字体选择器开着则刷新 */
        void onFontImported() {
            if (pickerView != null && pickerView.getVisibility() == View.VISIBLE) showFontPicker();
        }

        void showFontPicker() {
            if (root == null) return;
            if (pickerView != null) root.removeView(pickerView);
            ScrollView sv = new ScrollView(act);
            sv.setBackgroundColor(Ui.WHITE);
            sv.setClickable(true);
            sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
            sv.setVerticalScrollBarEnabled(false);
            LinearLayout box = new LinearLayout(act);
            box.setOrientation(LinearLayout.VERTICAL);
            int pad = Ui.dp(act, 14);
            box.setPadding(pad, pad, pad, pad);
            sv.addView(box);

            LinearLayout header = new LinearLayout(act);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            TextView title = Ui.text(act, "选择字体", 22);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            header.addView(title, Ui.weight1());
            header.addView(Ui.btn(act, "关闭", new View.OnClickListener() {
                @Override public void onClick(View v) { hidePicker(); }
            }));
            box.addView(header);
            box.addView(Ui.divider(act));

            final String current = Prefs.fontKey();
            List<Fonts.Choice> choices = Fonts.choices(act);
            for (int i = 0; i < choices.size(); i++) {
                final Fonts.Choice ch = choices.get(i);
                boolean sel = ch.key.equals(current);

                LinearLayout item = new LinearLayout(act);
                item.setOrientation(LinearLayout.VERTICAL);
                item.setBackground(Ui.borderBg(act));
                item.setClickable(true);
                item.setFocusable(true);
                int ip = Ui.dp(act, 10);
                item.setPadding(ip, Ui.dp(act, 7), ip, Ui.dp(act, 8));

                TextView name = Ui.text(act, (sel ? "● " : "○ ") + ch.label, 13);
                name.setTextColor(Ui.inkColors());
                name.setDuplicateParentStateEnabled(true);
                name.setPadding(0, 0, 0, Ui.dp(act, 2));
                item.addView(name);

                TextView preview = Ui.text(act, PREVIEW_TEXT, 20);
                preview.setTextColor(Ui.inkColors());
                preview.setDuplicateParentStateEnabled(true);
                preview.setPadding(0, 0, 0, 0);
                try {
                    Typeface tf = Fonts.typeface(act, ch.key);
                    if (tf != null) preview.setTypeface(tf);
                } catch (Throwable ignored) {
                }
                item.addView(preview);

                item.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        Prefs.setFontKey(ch.key);
                        refreshFont(act);
                        cb.changed();
                        hidePicker();
                    }
                });

                LinearLayout.LayoutParams lp = Ui.matchWrap();
                lp.setMargins(0, Ui.dp(act, 8), 0, 0);
                box.addView(item, lp);
            }

            int padTop = Ui.dp(act, 14);
            LinearLayout.LayoutParams ilp = Ui.matchWrap();
            ilp.setMargins(0, padTop, 0, 0);
            box.addView(Ui.btn(act, "导入本地字体文件（.ttf/.otf/.ttc）…", new View.OnClickListener() {
                @Override public void onClick(View v) { cb.pickFont(); }
            }), ilp);

            pickerView = sv;
            root.addView(sv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
    }

    private SettingsPanel() {}

    static Panel create(final Activity a, final Callback cb) {
        final Panel panel = new Panel();
        panel.act = a;
        panel.cb = cb;
        panel.root = new FrameLayout(a);
        panel.root.setBackgroundColor(Ui.WHITE);
        panel.view = panel.root;

        ScrollView sv = new ScrollView(a);
        sv.setBackgroundColor(Ui.WHITE);
        sv.setClickable(true);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.setVerticalScrollBarEnabled(false);
        final LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(a, 18);
        box.setPadding(pad, pad, pad, pad);
        sv.addView(box);
        panel.root.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView title = Ui.text(a, "阅读设置", 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title);

        // 字号
        final TextView sizeVal = Ui.text(a, String.valueOf(Prefs.fontSize()), 16);
        sizeVal.setGravity(Gravity.CENTER);
        box.addView(stepper(a, "字号", sizeVal, -1, 12, 48, 2,
                new IntSupplier() { @Override public int getAsInt() { return Prefs.fontSize(); } },
                new IntConsumer() { @Override public void accept(int v) { Prefs.setFontSize(v); } },
                cb));

        // 行距
        final TextView lsVal = Ui.text(a, String.format(Locale.US, "%.1f", Prefs.lineSpacing()), 16);
        lsVal.setGravity(Gravity.CENTER);
        box.addView(row(a, "行距", lsVal,
                Ui.btn(a, "−", new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        Prefs.setLineSpacing(Math.max(1.0f, Math.round((Prefs.lineSpacing() - 0.1f) * 10) / 10f));
                        lsVal.setText(String.format(Locale.US, "%.1f", Prefs.lineSpacing()));
                        cb.changed();
                    }
                }),
                Ui.btn(a, "+", new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        Prefs.setLineSpacing(Math.min(2.6f, Math.round((Prefs.lineSpacing() + 0.1f) * 10) / 10f));
                        lsVal.setText(String.format(Locale.US, "%.1f", Prefs.lineSpacing()));
                        cb.changed();
                    }
                })));

        // 字重（拖拽条）
        LinearLayout weightHeader = new LinearLayout(a);
        weightHeader.setOrientation(LinearLayout.HORIZONTAL);
        weightHeader.setGravity(Gravity.CENTER_VERTICAL);
        weightHeader.setPadding(0, Ui.dp(a, 5), 0, 0);
        weightHeader.addView(Ui.text(a, "字重（0–100）", 16), Ui.weight1());
        final TextView weightVal = Ui.text(a, String.valueOf(Prefs.weight()), 16);
        weightVal.setGravity(Gravity.END);
        weightHeader.addView(weightVal);
        box.addView(weightHeader);

        final Slider weightSlider = new Slider(a);
        weightSlider.setRange(0, 100);
        weightSlider.setValue(Prefs.weight());
        weightSlider.setListener(new Slider.Listener() {
            @Override public void onLive(int value) {
                weightVal.setText(String.valueOf(value));
            }
            @Override public void onCommit(int value) {
                weightVal.setText(String.valueOf(value));
                Prefs.setWeight(value);
                cb.changed();
            }
        });
        box.addView(weightSlider);

        // 四边距
        final TextView mlVal = Ui.text(a, String.valueOf(Prefs.marginLeftDp()), 16);
        mlVal.setGravity(Gravity.CENTER);
        box.addView(stepper(a, "左边距", mlVal, -1, 0, 64, 1,
                new IntSupplier() { @Override public int getAsInt() { return Prefs.marginLeftDp(); } },
                new IntConsumer() { @Override public void accept(int v) { Prefs.setMarginLeftDp(v); } },
                cb));

        final TextView mrVal = Ui.text(a, String.valueOf(Prefs.marginRightDp()), 16);
        mrVal.setGravity(Gravity.CENTER);
        box.addView(stepper(a, "右边距", mrVal, -1, 0, 64, 1,
                new IntSupplier() { @Override public int getAsInt() { return Prefs.marginRightDp(); } },
                new IntConsumer() { @Override public void accept(int v) { Prefs.setMarginRightDp(v); } },
                cb));

        final TextView mtVal = Ui.text(a, String.valueOf(Prefs.marginTopDp()), 16);
        mtVal.setGravity(Gravity.CENTER);
        box.addView(stepper(a, "上边距", mtVal, -1, 0, 80, 1,
                new IntSupplier() { @Override public int getAsInt() { return Prefs.marginTopDp(); } },
                new IntConsumer() { @Override public void accept(int v) { Prefs.setMarginTopDp(v); } },
                cb));

        final TextView mbVal = Ui.text(a, String.valueOf(Prefs.marginBottomDp()), 16);
        mbVal.setGravity(Gravity.CENTER);
        box.addView(stepper(a, "下边距（可为负）", mbVal, -1, -80, 64, 1,
                new IntSupplier() { @Override public int getAsInt() { return Prefs.marginBottomDp(); } },
                new IntConsumer() { @Override public void accept(int v) { Prefs.setMarginBottomDp(v); } },
                cb));

        // 开关项
        final TextView[] toggle = new TextView[TOGGLE_COUNT];
        toggle[0] = Ui.btn(a, indentLabel(), new View.OnClickListener() {
            @Override public void onClick(View v) {
                Prefs.setIndent(!Prefs.indent());
                toggle[0].setText(indentLabel());
                cb.changed();
            }
        });
        box.addView(gap(a, 6));
        box.addView(toggle[0]);

        toggle[1] = Ui.btn(a, bgLabel(), new View.OnClickListener() {
            @Override public void onClick(View v) {
                int m = (Prefs.bgMode() + 1) % Theme.NAMES.length;
                Prefs.setBgMode(m);
                Prefs.setInvert(m == 3);
                toggle[1].setText(bgLabel());
                Ui.refreshTheme(a);
                cb.changed();
                if (a instanceof ReaderActivity) ((ReaderActivity) a).reapplyTheme();
                else if (a instanceof MainActivity) a.recreate();
            }
        });
        box.addView(gap(a, 6));
        box.addView(toggle[1]);

        toggle[2] = Ui.btn(a, keepLabel(), new View.OnClickListener() {
            @Override public void onClick(View v) {
                Prefs.setKeepOn(!Prefs.keepOn());
                toggle[2].setText(keepLabel());
                cb.changed();
            }
        });
        box.addView(gap(a, 6));
        box.addView(toggle[2]);

        toggle[3] = Ui.btn(a, tapBothLabel(), new View.OnClickListener() {
            @Override public void onClick(View v) {
                Prefs.setTapBothNext(!Prefs.tapBothNext());
                toggle[3].setText(tapBothLabel());
            }
        });
        box.addView(gap(a, 6));
        box.addView(toggle[3]);

        toggle[4] = Ui.btn(a, swipeBothLabel(), new View.OnClickListener() {
            @Override public void onClick(View v) {
                Prefs.setSwipeBothNext(!Prefs.swipeBothNext());
                toggle[4].setText(swipeBothLabel());
            }
        });
        box.addView(gap(a, 6));
        box.addView(toggle[4]);

        toggle[5] = Ui.btn(a, fullscreenLabel(), new View.OnClickListener() {
            @Override public void onClick(View v) {
                Prefs.setFullscreen(!Prefs.fullscreen());
                toggle[5].setText(fullscreenLabel());
                if (a instanceof ReaderActivity) ((ReaderActivity) a).applyFullscreen();
            }
        });
        box.addView(gap(a, 6));
        box.addView(toggle[5]);

        toggle[6] = Ui.btn(a, bgmLabel(), new View.OnClickListener() {
            @Override public void onClick(View v) {
                Prefs.setBgmOn(!Prefs.bgmOn());
                toggle[6].setText(bgmLabel());
                cb.changed();
            }
        });
        box.addView(gap(a, 6));
        box.addView(toggle[6]);

        // 听书提供商
        box.addView(gap(a, 14));
        box.addView(Ui.text(a, "听书提供商（点击切换）", 15));
        final TextView provBtn = Ui.btn(a, ttsProviderLabel(), null);
        provBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Prefs.setTtsProvider((Prefs.ttsProvider() + 1) % 3);
                provBtn.setText(ttsProviderLabel());
                cb.changed();
            }
        });
        panel.ttsProviderBtn = provBtn;
        LinearLayout.LayoutParams plp = Ui.matchWrap();
        plp.setMargins(0, Ui.dp(a, 6), 0, 0);
        box.addView(provBtn, plp);
        box.addView(Ui.text(a, "MiMo：白桦(旁白)/冰糖/茉莉/苏打；DeepSeek：tide(男)/stella(女)；混用：旁白用 DeepSeek tide，对话用 MiMo", 12));

        // 听书 API Key（MiMo）
        box.addView(gap(a, 14));
        box.addView(Ui.text(a, "听书 API Key（MiMo TTS，自行填写）", 15));
        final EditText keyEdit = new EditText(a);
        keyEdit.setSingleLine(true);
        keyEdit.setTextSize(14);
        keyEdit.setTextColor(Ui.BLACK);
        keyEdit.setBackground(Ui.borderBg(a));
        keyEdit.setPadding(Ui.dp(a, 10), Ui.dp(a, 8), Ui.dp(a, 10), Ui.dp(a, 8));
        keyEdit.setText(Prefs.ttsKey());
        keyEdit.setHint("粘贴 API Key");
        keyEdit.setHintTextColor(0xFF888888);
        panel.ttsKeyEdit = keyEdit;
        LinearLayout.LayoutParams klp = Ui.matchWrap();
        klp.setMargins(0, Ui.dp(a, 6), 0, 0);
        box.addView(keyEdit, klp);
        LinearLayout.LayoutParams slp = Ui.matchWrap();
        slp.setMargins(0, Ui.dp(a, 6), 0, 0);
        box.addView(Ui.btn(a, "保存 API Key", new View.OnClickListener() {
            @Override public void onClick(View v) {
                Prefs.setTtsKey(keyEdit.getText() == null ? "" : keyEdit.getText().toString());
                cb.changed();
            }
        }), slp);

        // 听书 API Key（DeepSeek）
        box.addView(gap(a, 10));
        box.addView(Ui.text(a, "听书 API Key（DeepSeek TTS，自行填写）", 15));
        final EditText dsKeyEdit = new EditText(a);
        dsKeyEdit.setSingleLine(true);
        dsKeyEdit.setTextSize(14);
        dsKeyEdit.setTextColor(Ui.BLACK);
        dsKeyEdit.setBackground(Ui.borderBg(a));
        dsKeyEdit.setPadding(Ui.dp(a, 10), Ui.dp(a, 8), Ui.dp(a, 10), Ui.dp(a, 8));
        dsKeyEdit.setText(Prefs.ttsKeyDeepSeek());
        dsKeyEdit.setHint("粘贴 DeepSeek API Key");
        dsKeyEdit.setHintTextColor(0xFF888888);
        panel.ttsKeyDsEdit = dsKeyEdit;
        LinearLayout.LayoutParams dlp = Ui.matchWrap();
        dlp.setMargins(0, Ui.dp(a, 6), 0, 0);
        box.addView(dsKeyEdit, dlp);
        LinearLayout.LayoutParams dlp2 = Ui.matchWrap();
        dlp2.setMargins(0, Ui.dp(a, 6), 0, 0);
        box.addView(Ui.btn(a, "保存 DeepSeek API Key", new View.OnClickListener() {
            @Override public void onClick(View v) {
                Prefs.setTtsKeyDeepSeek(dsKeyEdit.getText() == null ? "" : dsKeyEdit.getText().toString());
                cb.changed();
            }
        }), dlp2);

        // 字体
        box.addView(gap(a, 14));
        final TextView fontLabel = Ui.text(a, "当前字体：" + Fonts.labelOf(a, Prefs.fontKey()), 15);
        panel.fontLabel = fontLabel;
        box.addView(fontLabel);

        LinearLayout frow1 = new LinearLayout(a);
        frow1.setOrientation(LinearLayout.HORIZONTAL);
        frow1.setPadding(0, Ui.dp(a, 6), 0, 0);
        frow1.addView(Ui.btn(a, "选择字体…", new View.OnClickListener() {
            @Override public void onClick(View v) { panel.showFontPicker(); }
        }), Ui.weight1());
        frow1.addView(Ui.btn(a, "导入字体文件…", new View.OnClickListener() {
            @Override public void onClick(View v) { cb.pickFont(); }
        }), Ui.weight1());
        box.addView(frow1);

        box.addView(gap(a, 6));
        box.addView(Ui.btn(a, "恢复默认字体（系统衬线）", new View.OnClickListener() {
            @Override public void onClick(View v) {
                Prefs.setFontKey(Fonts.DEFAULT);
                panel.refreshFont(a);
                cb.changed();
            }
        }));

        box.addView(gap(a, 16));
        TextView syncTitle = Ui.text(a, "书架/进度同步（两台手机）", 16);
        syncTitle.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(syncTitle);
        TextView syncTip = Ui.text(a, "同步文件：" + SyncStore.displayPath(a)
                + "\n用 Syncthing / 网盘同步等工具把该文件（和书架目录）在两台手机间同步即可；也可手动点下面按钮导入导出。", 12);
        box.addView(syncTip);
        LinearLayout srow = new LinearLayout(a);
        srow.setOrientation(LinearLayout.HORIZONTAL);
        srow.setPadding(0, Ui.dp(a, 6), 0, 0);
        srow.addView(Ui.btn(a, "导出进度", new View.OnClickListener() {
            @Override public void onClick(View v) {
                final int n = SyncStore.export(a.getApplicationContext());
                Toast.makeText(a.getApplicationContext(),
                        n >= 0 ? ("已导出 " + n + " 本到 " + SyncStore.displayPath(a)) : "导出失败（无存储权限？）",
                        Toast.LENGTH_LONG).show();
            }
        }), Ui.weight1());
        srow.addView(Ui.btn(a, "导入合并", new View.OnClickListener() {
            @Override public void onClick(View v) {
                int n = SyncStore.importFromFile(a.getApplicationContext());
                Toast.makeText(a.getApplicationContext(),
                        n >= 0 ? ("已合并 " + n + " 本的进度") : "没有找到可导入的同步文件",
                        Toast.LENGTH_LONG).show();
                if (n > 0) cb.changed();
            }
        }), Ui.weight1());
        box.addView(srow);

        // 局域网同步
        box.addView(gap(a, 16));
        TextView lanTitle = Ui.text(a, "局域网同步（同一 Wi-Fi）", 16);
        lanTitle.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(lanTitle);
        final TextView lanStatus = Ui.text(a, lanStatusText(), 12);
        box.addView(lanStatus);
        LinearLayout lrow = new LinearLayout(a);
        lrow.setOrientation(LinearLayout.HORIZONTAL);
        lrow.setPadding(0, Ui.dp(a, 6), 0, 0);
        final TextView[] shareBtn = new TextView[1];
        shareBtn[0] = Ui.btn(a, LanSync.isRunning() ? "关闭共享" : "开启共享", new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (LanSync.isRunning()) {
                    LanSync.stop();
                } else {
                    String addr = LanSync.start(a.getApplicationContext());
                    if (addr == null) {
                        Toast.makeText(a.getApplicationContext(), "开启共享失败（端口被占用？）", Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(a.getApplicationContext(), "已开启共享：" + addr + "（保持此页面或 App 在前台）", Toast.LENGTH_LONG).show();
                    }
                }
                shareBtn[0].setText(LanSync.isRunning() ? "关闭共享" : "开启共享");
                lanStatus.setText(lanStatusText());
            }
        });
        lrow.addView(shareBtn[0], Ui.weight1());
        lrow.addView(Ui.btn(a, "发现设备并同步…", new View.OnClickListener() {
            @Override public void onClick(View v) {
                lanStatus.setText("正在局域网内发现设备…");
                new Thread(new Runnable() {
                    @Override public void run() {
                        final List<LanSync.Device> devs = LanSync.discover(2200);
                        a.runOnUiThread(new Runnable() {
                            @Override public void run() {
                                lanStatus.setText(lanStatusText());
                                if (devs.isEmpty()) {
                                    Toast.makeText(a.getApplicationContext(),
                                            "未发现设备：确认两台手机连同一 Wi-Fi、对方点了「开启共享」，且路由器未开 AP 隔离",
                                            Toast.LENGTH_LONG).show();
                                    return;
                                }
                                String[] names = new String[devs.size()];
                                for (int i = 0; i < devs.size(); i++) names[i] = devs.get(i).toString();
                                new AlertDialog.Builder(a)
                                        .setTitle("选择要同步的设备")
                                        .setItems(names, new android.content.DialogInterface.OnClickListener() {
                                            @Override public void onClick(android.content.DialogInterface d, int which) {
                                                final LanSync.Device dev = devs.get(which);
                                                Toast.makeText(a.getApplicationContext(), "正在与 " + dev.name + " 同步…", Toast.LENGTH_SHORT).show();
                                                new Thread(new Runnable() {
                                                    @Override public void run() {
                                                        final LanSync.SyncResult r = LanSync.syncWith(a.getApplicationContext(), dev);
                                                        a.runOnUiThread(new Runnable() {
                                                            @Override public void run() {
                                                                Toast.makeText(a.getApplicationContext(), r.message, Toast.LENGTH_LONG).show();
                                                                if (r.ok) cb.changed();
                                                            }
                                                        });
                                                    }
                                                }, "LanSync-Sync").start();
                                            }
                                        })
                                        .setNegativeButton("取消", null)
                                        .show();
                            }
                        });
                    }
                }, "LanSync-Discover").start();
            }
        }), Ui.weight1());
        box.addView(lrow);

        box.addView(gap(a, 18));
        box.addView(Ui.btn(a, "关闭", new View.OnClickListener() {
            @Override public void onClick(View v) { panel.root.setVisibility(View.GONE); }
        }));

        return panel;
    }

    /** 带 −/+ 的数值项通用实现：get/set + 范围 + 步长，显示值通过 label 传入 */
    private static LinearLayout stepper(Activity a, String label, TextView valueView,
                                        int unused, final int min, final int max, final int step,
                                        final IntSupplier get, final IntConsumer set, final Callback cb) {
        valueView.setGravity(Gravity.CENTER);
        return row(a, label, valueView,
                Ui.btn(a, "−", new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        int nv = Math.max(min, get.getAsInt() - step);
                        set.accept(nv);
                        valueView.setText(String.valueOf(nv));
                        cb.changed();
                    }
                }),
                Ui.btn(a, "+", new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        int nv = Math.min(max, get.getAsInt() + step);
                        set.accept(nv);
                        valueView.setText(String.valueOf(nv));
                        cb.changed();
                    }
                }));
    }

    private static String lanStatusText() {
        if (LanSync.isRunning()) {
            return "本机共享中：" + LanSync.localIp() + ":" + LanSync.activePort()
                    + "（实际端口以开启时提示为准；需与对方处于同一 Wi-Fi）";
        }
        return "未开启共享。两台手机连同一 Wi-Fi：A 点「开启共享」，B 点「发现设备并同步…」即可双向合并进度并互传缺失书籍（无需电脑/服务器）。";
    }

    private static String indentLabel() { return "段首缩进两格：" + (Prefs.indent() ? "开" : "关"); }
    private static String invertLabel() { return "夜间反色（黑底白字）：" + (Prefs.invert() ? "开" : "关"); }
    private static String bgLabel() { return "阅读背景色：" + Theme.NAMES[Math.max(0, Math.min(Theme.NAMES.length - 1, Prefs.bgMode()))]; }
    private static String keepLabel() { return "阅读时保持常亮：" + (Prefs.keepOn() ? "开" : "关"); }
    private static String tapBothLabel() { return "左右点击都到下一页：" + (Prefs.tapBothNext() ? "开" : "关"); }
    private static String swipeBothLabel() { return "左滑右滑都到下一页：" + (Prefs.swipeBothNext() ? "开" : "关"); }
    private static String bgmLabel() { return "听书时播放背景音乐：" + (Prefs.bgmOn() ? "开" : "关"); }
    private static String ttsProviderLabel() {
        String[] n = Prefs.ttsProviderNames();
        return "当前提供商：" + n[Prefs.ttsProvider()];
    }
    private static String fullscreenLabel() { return "沉浸式全屏（隐藏系统栏）：" + (Prefs.fullscreen() ? "开" : "关"); }

    private static View gap(Activity a, int dp) {
        View v = new View(a);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(a, dp)));
        return v;
    }

    private static LinearLayout row(Activity a, String label, View value, View minus, View plus) {
        LinearLayout r = new LinearLayout(a);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, Ui.dp(a, 5), 0, Ui.dp(a, 5));
        TextView lab = Ui.text(a, label, 16);
        r.addView(lab, Ui.weight1());
        r.addView(minus);
        value.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(a, 60), ViewGroup.LayoutParams.WRAP_CONTENT));
        r.addView(value);
        r.addView(plus);
        return r;
    }
}
