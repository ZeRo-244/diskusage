/*
 * DiskUsage - displays sdcard usage on android.
 * Copyright (C) 2008-2011 Ivan Volosyuk
 *
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.

 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.

 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */

package com.google.android.diskusage.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ListView;
import android.widget.TextView;
import androidx.annotation.NonNull;
import com.google.android.diskusage.R;
import com.google.android.diskusage.databinding.ActivityCommonBinding;
import com.google.android.diskusage.filesystem.entity.FileSystemEntry;
import com.google.android.diskusage.filesystem.mnt.MountPoint;
import com.google.android.diskusage.filesystem.mnt.RootMountPoint;
import com.google.android.diskusage.utils.DeviceHelper;
import com.google.android.diskusage.utils.IOHelper;
import timber.log.Timber;
import java.io.BufferedReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.TreeMap;

public class SelectActivity extends Activity {
  private static final String BUNDLE_KEYS = "keys";
  private static final String FAVOURITES_PREFS = "favourites";

  private AlertDialog dialog;
  private EditText filterView;
  private final List<Option> options = new ArrayList<>();
  private MountOptionAdapter adapter;

  Map<String, Bundle> bundles = new TreeMap<>();
  private boolean expandRootMountPoints;
  /** Root-mount tree nodes the user has expanded. Kept across dialog rebuilds. */
  private final Set<String> expandedNodes = new HashSet<>();
  private String filterText = "";

  private abstract class AbstractUsageAction implements Runnable {
    public void runAction(String key, Class<?> viewer) {
      Intent i = new Intent(SelectActivity.this, viewer);
      i.putExtra(DiskUsage.KEY_KEY, key);
      Bundle bundle = bundles.get(key);
      if (bundle != null) {
        i.putExtra(DiskUsage.STATE_KEY, bundle);
      }
      startActivityForResult(i, 0);
    }
  }

  private class DiskUsageAction extends AbstractUsageAction {
    private final MountPoint mountPoint;

    DiskUsageAction(MountPoint mountPoint) {
      this.mountPoint = mountPoint;
    }

    public void run() {
      runAction(mountPoint.getKey(), PermissionRequestActivity.class);
    }
  }

  private class ShowHideAction implements Runnable {
    public void run() {
      Intent i = new Intent(SelectActivity.this, ShowHideMountPointsActivity.class);
      startActivity(i);
    }
  }

  public Handler handler = new Handler();
  public Runnable checkForMountsUpdates = new Runnable() {
    @Override
    public void run() {
      boolean reload = false;
      try {
        BufferedReader reader = IOHelper.getProcMountsReader();
        String line;
        int checksum = 0;
        while ((line = reader.readLine()) != null) {
          checksum += line.length();
        }
        reader.close();
        if (checksum != RootMountPoint.checksum) {
          Timber.d("%s vs %s", checksum, RootMountPoint.checksum);
          reload = true;
        }
      } catch (Throwable ignored) {}

      if (reload) {
        MountPoint.reset();
        refreshOptions();
      }
      handler.postDelayed(this, 2000);
    }
  };

  private Set<String> getFavourites() {
    return new HashSet<>(
        getSharedPreferences(FAVOURITES_PREFS, Context.MODE_PRIVATE).getAll().keySet());
  }

  private void toggleFavourite(String root) {
    SharedPreferences prefs = getSharedPreferences(FAVOURITES_PREFS, Context.MODE_PRIVATE);
    if (prefs.contains(root)) {
      prefs.edit().remove(root).apply();
    } else {
      prefs.edit().putBoolean(root, true).apply();
    }
  }

  /** A single row in the selection dialog. */
  private static class Option {
    final String label;
    /** Null for non-clickable rows (e.g. "No matches"). */
    final Runnable action;
    /** Non-null only for rooted mount points, which can be starred as favourites. */
    final String favRoot;
    final boolean starred;
    /** Tree indentation level; -1 = not part of the root-mount tree (no arrow column). */
    int depth = -1;
    /** Number of mount points nested below this tree node (0 = leaf). */
    int descendants;
    boolean expanded;

    Option(String label, Runnable action, String favRoot, boolean starred) {
      this.label = label;
      this.action = action;
      this.favRoot = favRoot;
      this.starred = starred;
    }
  }

  private class MountOptionAdapter extends BaseAdapter {
    private final LayoutInflater inflater = LayoutInflater.from(SelectActivity.this);
    private final int indentPx = (int) (16 * getResources().getDisplayMetrics().density);

    @Override public int getCount() { return options.size(); }
    @Override public Object getItem(int position) { return options.get(position); }
    @Override public long getItemId(int position) { return position; }
    @Override public boolean isEnabled(int position) { return options.get(position).action != null; }
    @Override public boolean areAllItemsEnabled() { return false; }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
      View row = convertView != null
          ? convertView : inflater.inflate(R.layout.select_mount_row, parent, false);
      final Option opt = options.get(position);

      TextView expand = row.findViewById(R.id.mount_expand);
      if (opt.depth < 0) {
        expand.setVisibility(View.GONE);
      } else {
        expand.setVisibility(View.VISIBLE);
        if (opt.descendants > 0) {
          expand.setText(opt.expanded ? "▾" : "▸");  // ▾ / ▸
          expand.setOnClickListener(v -> {
            if (!expandedNodes.remove(opt.favRoot)) expandedNodes.add(opt.favRoot);
            refreshOptions();
          });
        } else {
          expand.setText("");
          expand.setOnClickListener(null);
          expand.setClickable(false);
        }
      }
      row.setPaddingRelative(
          (int) (12 * getResources().getDisplayMetrics().density) + Math.max(opt.depth, 0) * indentPx,
          row.getPaddingTop(), row.getPaddingEnd(), row.getPaddingBottom());

      TextView title = row.findViewById(R.id.mount_title);
      title.setText(opt.descendants > 0 ? opt.label + "  (" + opt.descendants + ")" : opt.label);
      title.setEnabled(opt.action != null);

      ImageButton star = row.findViewById(R.id.mount_star);
      if (opt.favRoot != null) {
        star.setVisibility(View.VISIBLE);
        star.setImageResource(opt.starred
            ? android.R.drawable.btn_star_big_on : android.R.drawable.btn_star_big_off);
        star.setOnClickListener(v -> {
          toggleFavourite(opt.favRoot);
          refreshOptions();
        });
      } else {
        star.setVisibility(View.GONE);
        star.setOnClickListener(null);
      }
      return row;
    }
  }

  /** Nearest ancestor of {@code path} that is itself a listed mount point, ignoring "/". */
  private static String parentMount(String path, Set<String> roots) {
    for (int i = path.lastIndexOf('/'); i > 0; i = path.lastIndexOf('/', i - 1)) {
      String candidate = path.substring(0, i);
      if (roots.contains(candidate)) return candidate;
    }
    return null;
  }

  /** Total number of tree nodes below {@code root}. */
  private static int countDescendants(String root, Map<String, List<MountPoint>> children) {
    List<MountPoint> kids = children.get(root);
    if (kids == null) return 0;
    int n = kids.size();
    for (MountPoint k : kids) n += countDescendants(k.getRoot(), children);
    return n;
  }

  private void addTreeNode(MountPoint mp, String parent, int depth,
                           Map<String, List<MountPoint>> children) {
    String root = mp.getRoot();
    // Children show their path relative to the parent mount to keep rows short.
    String label = parent == null ? root : root.substring(parent.length() + 1);
    Option opt = new Option(label, new DiskUsageAction(mp), root, false);
    opt.depth = depth;
    opt.descendants = countDescendants(root, children);
    opt.expanded = expandedNodes.contains(root);
    options.add(opt);
    if (opt.expanded && opt.descendants > 0) {
      for (MountPoint child : children.get(root)) {
        addTreeNode(child, root, depth + 1, children);
      }
    }
  }

  /** Rebuilds the option rows in place (keeps the dialog, filter text and focus). */
  private void refreshOptions() {
    options.clear();

    for (MountPoint mountPoint : MountPoint.getMountPoints(this)) {
      options.add(new Option(mountPoint.getTitle(), new DiskUsageAction(mountPoint), null, false));
    }

    boolean rootListShown = false;
    if (DeviceHelper.isDeviceRooted()) {
      final Set<String> favourites = getFavourites();
      final Set<String> ignores =
          getSharedPreferences("ignore_list", Context.MODE_PRIVATE).getAll().keySet();
      final List<MountPoint> rootedMountPoints = RootMountPoint.getRootedMountPoints(this);

      // Favourites section: starred rooted mount points, surfaced above the
      // "root required" section (between it and the external storage entries).
      for (MountPoint mountPoint : rootedMountPoints) {
        if (favourites.contains(mountPoint.getRoot())) {
          options.add(new Option(
              mountPoint.getRoot(), new DiskUsageAction(mountPoint), mountPoint.getRoot(), true));
        }
      }

      // Root required section. Favourites are moved out of it (not duplicated).
      // Auto-expands when the user has a hide list.
      if (!ignores.isEmpty() || expandRootMountPoints) {
        rootListShown = true;
        List<MountPoint> visible = new ArrayList<>();
        for (MountPoint mountPoint : rootedMountPoints) {
          if (favourites.contains(mountPoint.getRoot())) continue;
          if (ignores.contains(mountPoint.getRoot())) continue;
          visible.add(mountPoint);
        }
        Collections.sort(visible, (a, b) -> a.getRoot().compareTo(b.getRoot()));

        if (!filterText.isEmpty()) {
          // Filtering: flat list of every matching mount point (full paths).
          String needle = filterText.toLowerCase(Locale.ROOT);
          int matches = 0;
          for (MountPoint mp : visible) {
            if (!mp.getRoot().toLowerCase(Locale.ROOT).contains(needle)) continue;
            options.add(new Option(mp.getRoot(), new DiskUsageAction(mp), mp.getRoot(), false));
            matches++;
          }
          if (matches == 0) {
            options.add(new Option(getString(R.string.mount_filter_no_matches), null, null, false));
          }
        } else {
          // Tree: nest each mount point under its nearest listed ancestor ("/" excluded,
          // otherwise everything would collapse under it).
          Set<String> roots = new HashSet<>();
          for (MountPoint mp : visible) roots.add(mp.getRoot());
          Map<String, List<MountPoint>> children = new HashMap<>();
          List<MountPoint> top = new ArrayList<>();
          for (MountPoint mp : visible) {
            String parent = parentMount(mp.getRoot(), roots);
            if (parent == null) {
              top.add(mp);
            } else {
              List<MountPoint> kids = children.get(parent);
              if (kids == null) {
                kids = new ArrayList<>();
                children.put(parent, kids);
              }
              kids.add(mp);
            }
          }
          for (MountPoint mp : top) addTreeNode(mp, null, 0, children);
        }
        options.add(new Option("[Show/hide]", new ShowHideAction(), null, false));
      } else {
        options.add(new Option("[Root required]", () -> {
          expandRootMountPoints = true;
          refreshOptions();
        }, null, false));
      }
    }

    if (filterView != null) {
      filterView.setVisibility(rootListShown ? View.VISIBLE : View.GONE);
    }
    if (adapter != null) adapter.notifyDataSetChanged();
  }

  public void makeDialog() {
    View content = getLayoutInflater().inflate(R.layout.select_mount_dialog, null);
    filterView = content.findViewById(R.id.mount_filter);
    filterView.setText(filterText);
    filterView.addTextChangedListener(new TextWatcher() {
      @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
      @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
      @Override
      public void afterTextChanged(Editable s) {
        filterText = s.toString().trim();
        refreshOptions();
      }
    });

    ListView list = content.findViewById(R.id.mount_list);
    adapter = new MountOptionAdapter();
    list.setAdapter(adapter);
    list.setOnItemClickListener((parent, view, position, id) -> {
      Runnable action = options.get(position).action;
      if (action != null) action.run();
    });
    refreshOptions();

    dialog = new AlertDialog.Builder(this)
        .setTitle(R.string.ask_view)
        .setView(content)
        .setOnCancelListener(d -> finish())
        .create();
    // Back: first clears the filter, then collapses the root list, then exits.
    dialog.setOnKeyListener((d, keyCode, event) -> {
      if (keyCode != KeyEvent.KEYCODE_BACK || event.getAction() != KeyEvent.ACTION_UP) {
        return false;
      }
      if (!filterText.isEmpty()) {
        filterView.setText("");
        return true;
      }
      if (expandRootMountPoints) {
        expandRootMountPoints = false;
        refreshOptions();
        return true;
      }
      return false;
    });
    dialog.show();
  }

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    FileSystemEntry.setupStrings(this);
    ActivityCommonBinding binding = ActivityCommonBinding.inflate(getLayoutInflater());
    setContentView(binding.getRoot());
  }

  @Override
  protected void onResume() {
    super.onResume();
    makeDialog();
    handler.post(checkForMountsUpdates);
  }

  @Override
  protected void onPause() {
    if (dialog.isShowing()) dialog.dismiss();
    handler.removeCallbacks(checkForMountsUpdates);
    super.onPause();
  }

  @Override
  protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    super.onActivityResult(requestCode, resultCode, data);
    if (data == null) return;
    Bundle state = data.getBundleExtra(DiskUsage.STATE_KEY);
    String key = data.getStringExtra(DiskUsage.KEY_KEY);
    bundles.put(key, state);
  }

  @Override
  protected void onSaveInstanceState(@NonNull Bundle outState) {
    super.onSaveInstanceState(outState);
    for (Entry<String, Bundle> entry : bundles.entrySet()) {
      outState.putBundle(entry.getKey(), entry.getValue());
    }
    String[] keys = bundles.keySet().toArray(new String[0]);
    outState.putStringArray(BUNDLE_KEYS, keys);
  }

  @Override
  protected void onRestoreInstanceState(Bundle savedInstanceState) {
    super.onRestoreInstanceState(savedInstanceState);
    for (String key : savedInstanceState.getStringArray(BUNDLE_KEYS)) {
      bundles.put(key, savedInstanceState.getBundle(key));
    }
  }
}
