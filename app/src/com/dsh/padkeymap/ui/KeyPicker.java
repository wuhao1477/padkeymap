package com.dsh.padkeymap.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import com.dsh.padkeymap.KeyNames;
import com.dsh.padkeymap.R;

import java.util.ArrayList;
import java.util.List;

/**
 * 按键选择器 —— 替代 Spinner。
 *
 * <p>可选键有 90 多个，塞进 Spinner 里翻起来是场灾难（而且 Android 的
 * Spinner 下拉在深色主题下样式很糟）。改成「点一下弹出可搜索列表」：
 * 输入 ctrl / win / 语言 / 17 都能直接过滤到。
 *
 * <p>选择结果用 Android keycode 表示，由调用方自己转 evdev。
 */
public final class KeyPicker {

    /** 选中回调 */
    public interface OnPick { void onPick(int keycode); }

    private KeyPicker() { }

    public static void show(Activity a, int current, OnPick cb) {
        View root = LayoutInflater.from(a).inflate(R.layout.dlg_key_picker, null);
        EditText etFilter = root.findViewById(R.id.etFilter);
        ListView lv = root.findViewById(R.id.lvKeys);
        TextView tvEmpty = root.findViewById(R.id.tvEmpty);

        // 打平成列表，便于过滤
        final List<Integer> codes = new ArrayList<>(KeyNames.KEYS.keySet());
        final List<String> names = new ArrayList<>(KeyNames.KEYS.values());

        final AlertDialog dlg = new AlertDialog.Builder(a)
                .setTitle("选择按键")
                .setView(root)
                .setNegativeButton("取消", null)
                .create();

        final Adapter adapter = new Adapter(a, codes, names);
        lv.setAdapter(adapter);

        // 打开时滚到当前选中项附近，省得每次都要找
        int idx = codes.indexOf(current);
        if (idx >= 0) lv.setSelection(Math.max(0, idx - 3));

        lv.setOnItemClickListener((parent, view, position, id) -> {
            cb.onPick(adapter.codeAt(position));
            dlg.dismiss();
        });

        etFilter.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a1, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a1, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                adapter.filter(s.toString());
                boolean empty = adapter.getCount() == 0;
                tvEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
                lv.setVisibility(empty ? View.GONE : View.VISIBLE);
            }
        });

        dlg.show();
        etFilter.requestFocus();
    }

    /** 可过滤的键名列表适配器 */
    private static class Adapter extends BaseAdapter {

        private final Context ctx;
        private final List<Integer> allCodes;
        private final List<String> allNames;
        private final List<Integer> codes = new ArrayList<>();
        private final List<String> names = new ArrayList<>();

        Adapter(Context c, List<Integer> codes, List<String> names) {
            this.ctx = c;
            this.allCodes = codes;
            this.allNames = names;
            filter("");
        }

        void filter(String q) {
            codes.clear();
            names.clear();
            for (int i = 0; i < allCodes.size(); i++) {
                int code = allCodes.get(i);
                String name = allNames.get(i);
                if (Ui.matches(name, code, q)) {
                    codes.add(code);
                    names.add(name);
                }
            }
            notifyDataSetChanged();
        }

        int codeAt(int pos) { return codes.get(pos); }

        @Override public int getCount() { return codes.size(); }
        @Override public Object getItem(int p) { return names.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null) {
                convertView = LayoutInflater.from(ctx).inflate(R.layout.item_key, parent, false);
            }
            ((TextView) convertView.findViewById(R.id.name)).setText(names.get(position));
            ((TextView) convertView.findViewById(R.id.meta))
                    .setText("keycode " + codes.get(position));
            return convertView;
        }
    }
}
