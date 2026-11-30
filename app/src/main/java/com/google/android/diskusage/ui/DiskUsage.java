/*
 * DiskUsage - displays sdcard usage on android.
 * Copyright (C) 2008 Ivan Volosyuk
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

import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.PackageManager.NameNotFoundException;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.FileUriExposedException;
import android.os.Handler;
import android.provider.Settings;
import androidx.annotation.NonNull;
import androidx.core.content.FileProvider;
import androidx.lifecycle.ViewModelProvider;

import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.webkit.MimeTypeMap;

import com.google.android.diskusage.BuildConfig;
import com.google.android.diskusage.datasource.fast.LegacyFileImpl;
import com.google.android.diskusage.datasource.fast.StatFsSourceImpl;
import com.google.android.diskusage.filesystem.Apps2SDLoader;
import com.google.android.diskusage.filesystem.BackgroundDelete;
import com.google.android.diskusage.filesystem.mnt.MountPoint;
import com.google.android.diskusage.core.NativeScanner;
import com.google.android.diskusage.R;
import com.google.android.diskusage.opengl.RendererManager;
import com.google.android.diskusage.core.Scanner;
import com.google.android.diskusage.databinding.ActivityCommonBinding;
import com.google.android.diskusage.datasource.StatFsSource;
import com.google.android.diskusage.filesystem.entity.FileSystemEntry;
import com.google.android.diskusage.filesystem.entity.FileSystemEntrySmall;
import com.google.android.diskusage.filesystem.entity.FileSystemFile;
import com.google.android.diskusage.filesystem.entity.FileSystemFreeSpace;
import com.google.android.diskusage.filesystem.entity.FileSystemPackage;
import com.google.android.diskusage.filesystem.entity.FileSystemRoot;
import com.google.android.diskusage.filesystem.entity.FileSystemSpecial;
import com.google.android.diskusage.filesystem.entity.FileSystemSuperRoot;
import com.google.android.diskusage.filesystem.entity.FileSystemSystemSpace;
import com.google.android.diskusage.ui.common.ScanProgressDialog;
import com.google.android.diskusage.utils.DeviceHelper;
import timber.log.Timber;

import org.jetbrains.annotations.Contract;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;

import splitties.toast.ToastKt;

public class DiskUsage extends LoadableActivity {

  // FIXME: wrap to direct requests to rendering thread
  public FileSystemState fileSystemState;
  public static final int RESULT_DELETE_CONFIRMED = 10;
  public static final int RESULT_DELETE_CANCELED = 11;

  public static final String STATE_KEY = "state";
  public static final String KEY_KEY = "key";

  public static final String DELETE_PATH_KEY = "path";
  public static final String DELETE_ABSOLUTE_PATH_KEY = "absolute_path";
  String key;

  private String pathToDelete;

  public DiskUsageMenu menu = new DiskUsageMenu(this);
  RendererManager rendererManager = new RendererManager(this);

  @Override
  protected void onCreate(Bundle icicle) {
    super.onCreate(icicle);
    final DiskUsageViewModel viewModel = new ViewModelProvider(this).get(DiskUsageViewModel.class);
    Timber.d("DiskUsage.onCreate()");
    ActivityCommonBinding binding = ActivityCommonBinding.inflate(getLayoutInflater());
    setContentView(binding.getRoot());
    menu.onCreate(viewModel);
    Intent i = getIntent();


    key = i.getStringExtra(KEY_KEY);
    if (key == null) {
      // Just close instead of crashing later
      finish();
      return;
    }
    Bundle receivedState = i.getBundleExtra(STATE_KEY);

    MountPoint mountPoint = MountPoint.getForKey(this, key);
    if (mountPoint == null) {
      finish();
      return;
    }
    Timber.d("DiskUsage.onCreate(), rootPath = %s, receivedState = %s",
            mountPoint.getRoot(), receivedState);
    if (receivedState != null) onRestoreInstanceState(receivedState);
  }

  ArrayList<Runnable> afterLoadAction = new ArrayList<>();

  public void applyPatternNewRoot(FileSystemSuperRoot newRoot, String searchQuery) {
    fileSystemState.replaceRootKeepCursor(newRoot, searchQuery);
  }

  @Override
  protected void onResume() {
    super.onResume();
    rendererManager.onResume();
    if (pkg_removed != null) {
      // Check if package removed
      String pkg_name = pkg_removed.pkg;
      PackageManager pm = getPackageManager();
      try {
        pm.getPackageInfo(pkg_name, 0);
      } catch (NameNotFoundException e) {
        if (fileSystemState != null)
          fileSystemState.removeInRenderThread(pkg_removed);
      }
      pkg_removed = null;
    }
    LoadFiles(this, (root, isCached) -> {
      fileSystemState = new FileSystemState(DiskUsage.this, root);
      rendererManager.makeView(fileSystemState, root);
      fileSystemState.startZoomAnimationInRenderThread(null, !isCached, false);

      for (Runnable r : afterLoadAction) {
        r.run();
      }
      afterLoadAction.clear();
      if (pathToDelete != null) {
        String path = pathToDelete;
        pathToDelete = null;
        continueDelete(path);
      }
    }, false);
  }

  @Override
  protected void onPause() {
    rendererManager.onPause();
    super.onPause();
    if (fileSystemState != null) {
      fileSystemState.killRenderThread();
      final Bundle savedState = new Bundle();
      fileSystemState.saveState(savedState);
      afterLoadAction.add(() -> fileSystemState.restoreStateInRenderThread(savedState));
    }
  }

  @Override
  public void onActivityResult(int a, int result, Intent i) {
    super.onActivityResult(a, result, i);
    if (result != RESULT_DELETE_CONFIRMED) return;
    pathToDelete = i.getStringExtra("path");
  }

  @Override
  public boolean onCreateOptionsMenu(Menu menu) {
    this.menu.setupToolbarMenu(menu);
    return true;
  }

  private static abstract class VersionedPackageViewer {
    abstract void viewPackage(String pkg);

    @NonNull
    public static VersionedPackageViewer newInstance(DiskUsage context) {
      return context.new GingerbreadPackageViewer();
    }
  }

  private final class GingerbreadPackageViewer extends VersionedPackageViewer {
    @Override
    void viewPackage(String pkg) {
      Timber.d("Show package = %s", pkg);
      Intent viewIntent = new Intent(
          Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
          Uri.parse("package:" + pkg));
      startActivity(viewIntent);
    }
  }

  private final VersionedPackageViewer packageViewer =
    VersionedPackageViewer.newInstance(this);

  protected void viewPackage(@NonNull FileSystemPackage pkg) {
    packageViewer.viewPackage(pkg.pkg);
    // FIXME: reload package data instead of just removing it
    pkg_removed = pkg;
  }

  void continueDelete(String path) {
    FileSystemEntry entry = fileSystemState.masterRoot.getEntryByName(path, true);
    if (entry != null) {
      BackgroundDelete.startDelete(this, entry);
    } else {
      ToastKt.toast("Oops. Can't find directory to be deleted.");
    }
  }

  public void askForDeletion(@NonNull final FileSystemEntry entry) {
    final String path = entry.path2();
    final String fullPath = entry.absolutePath();
    Timber.d("Deletion requested for %s", path);

    if (entry instanceof FileSystemEntrySmall) {
      ToastKt.toast("Delete directory instead");
      return;
    }
    if (entry.children == null || entry.children.length == 0) {
      if (entry instanceof FileSystemPackage) {
        this.pkg_removed = (FileSystemPackage) entry;
        BackgroundDelete.startDelete(this, entry);
        return;
      }

      // Delete single file or directory
      new AlertDialog.Builder(this)
      .setTitle(new File(fullPath).isDirectory()
          ? getString(R.string.ask_to_delete_directory, path)
          : getString(R.string.ask_to_delete_file, path))
      .setPositiveButton(R.string.button_delete,
              (dialog, which) -> BackgroundDelete.startDelete(DiskUsage.this, entry))
      .setNegativeButton(android.R.string.cancel, null).create().show();
    } else {
      Intent i = new Intent(this, DeleteActivity.class);
      i.putExtra(DELETE_PATH_KEY, path);
      i.putExtra(DELETE_ABSOLUTE_PATH_KEY, fullPath);
      i.putExtra(DeleteActivity.NUM_FILES_KEY, entry.getNumFiles());

      i.putExtra(DiskUsage.KEY_KEY, this.key);
      i.putExtra(DeleteActivity.SIZE_KEY, entry.sizeString());
      this.startActivityForResult(i, 0);
    }
  }

  /**
   * Root scans show storage through its raw backing paths; the same files are usually also
   * reachable through the app-readable /storage view (this app has All-files access):
   * <ul>
   *   <li>/mnt/media_rw/&lt;uuid&gt;/... (raw SD card) -> /storage/&lt;uuid&gt;/...</li>
   *   <li>/data/media/&lt;user&gt;/... (raw internal storage) -> /storage/emulated/&lt;user&gt;/...</li>
   * </ul>
   * Prefer that, so no root copy is needed. (Android/data still stays unreadable this way.)
   */
  @NonNull
  private static File toAppReadableFile(@NonNull File file) {
    if (file.canRead()) return file;
    String p = file.getPath();
    String[][] mappings = {
        {"/mnt/media_rw/", "/storage/"},
        {"/data/media/", "/storage/emulated/"},
    };
    for (String[] m : mappings) {
      if (p.startsWith(m[0])) {
        File mapped = new File(m[1] + p.substring(m[0].length()));
        if (mapped.canRead()) return mapped;
      }
    }
    return file;
  }

  public void view(FileSystemEntry entry) {
    Intent intent = new Intent(Intent.ACTION_VIEW);
    intent.addCategory(Intent.CATEGORY_DEFAULT);

    if (entry instanceof FileSystemEntrySmall) {
      entry = entry.parent;
    }
    if (entry instanceof FileSystemPackage) {
      viewPackage((FileSystemPackage) entry);
      return;
    }
    if (entry.parent instanceof FileSystemPackage) {
      viewPackage((FileSystemPackage) entry.parent);
      return;
    }

    String path = entry.absolutePath();
    File file = toAppReadableFile(new File(path));
    if (!file.canRead()) {
      // e.g. a file seen through a root scan (/data/..., or Android/data on the raw
      // SD card mount): viewers read through this app, which can't read it. With root,
      // copy it via su into the app cache and open the copy.
      if (entry.children == null && DeviceHelper.isDeviceRooted()) {
        openRootOnly(path, entry.name, this::openFileWithViewer);
      } else {
        ToastKt.toast(R.string.cannot_open_root_only);
      }
      return;
    }
    Uri uri;
    try {
      uri = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
          ? FileProvider.getUriForFile(this, BuildConfig.APPLICATION_ID + ".provider", file)
          : Uri.fromFile(file);
    } catch (IllegalArgumentException e) {
      Timber.e(e, "view: no FileProvider root for %s", file);
      ToastKt.toast(R.string.no_viewer_found);
      return;
    }

    if (file.isDirectory()) {
      // Go on with default file manager
      // Shoud this be optional?
      intent = new Intent(Intent.ACTION_VIEW);
      intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      intent.setDataAndType(uri, "inode/directory");

      try {
        startActivity(intent);
        return;
      } catch (ActivityNotFoundException ignored) {
      }

      intent = new Intent("org.openintents.action.VIEW_DIRECTORY");
      intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      intent.setData(uri);

      try {
        startActivity(intent);
        return;
      } catch (ActivityNotFoundException|FileUriExposedException ignored) {
      }

      intent = new Intent("org.openintents.action.PICK_DIRECTORY");
      intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      intent.setData(uri);
      intent.putExtra("org.openintents.extra.TITLE",
          getString(R.string.title_in_oi_file_manager));
      intent.putExtra("org.openintents.extra.BUTTON_TEXT",
          getString(R.string.button_text_in_oi_file_manager));

      try {
        startActivity(intent);
        return;
      } catch (ActivityNotFoundException|FileUriExposedException ignored) {
      }

      // old Astro
      intent = new Intent(Intent.ACTION_VIEW);
      intent.addCategory(Intent.CATEGORY_DEFAULT);
      intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      intent.setDataAndType(uri, "vnd.android.cursor.item/com.metago.filemanager.dir");

      try {
        startActivity(intent);
        return;
      } catch (ActivityNotFoundException|FileUriExposedException ignored) {
      }

      ToastKt.toast(R.string.no_viewer_found);
      return;
    }

    openFileWithViewer(uri, entry.name);
  }

  /** Opens {@code uri} in a viewer chosen by the MIME type of {@code fileName}'s extension. */
  private void openFileWithViewer(Uri uri, String fileName) {
    int dot = fileName.lastIndexOf(".");
    Timber.d("openFileWithViewer: name=%s uri=%s", fileName, uri);
    if (dot != -1) {
      String extension = fileName.substring(dot + 1).toLowerCase();

      MimeTypeMap mimeTypeMap = MimeTypeMap.getSingleton();
      String mime = mimeTypeMap.getMimeTypeFromExtension(extension);
      Log.d("diskusage", "extension: " + extension + " mime: " + mime);

      try {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.addCategory(Intent.CATEGORY_DEFAULT);
        if (mime != null) {
          intent.setDataAndType(uri, mime);
        } else {
          intent.setDataAndType(uri, "binary/octet-stream");
        }
        intent.setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(intent);
        return;
      } catch (ActivityNotFoundException|FileUriExposedException ignored) {
        Log.e("diskusage", "Can't open viewer and crash", ignored);
      }
    }
    ToastKt.toast(R.string.no_viewer_found);
  }

  /** Something to do with a file once a shareable content:// URI for it exists. */
  private interface FileUriAction {
    void run(Uri uri, String fileName);
  }

  @NonNull
  private static String mimeTypeFor(@NonNull String fileName) {
    int dot = fileName.lastIndexOf('.');
    String mime = dot == -1 ? null : MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(fileName.substring(dot + 1).toLowerCase());
    return mime != null ? mime : "application/octet-stream";
  }

  /**
   * Gets a content:// URI for a file entry and runs {@code action} with it, using the same
   * routes as Open for files this app can't read (sdcardfs view, else root copy).
   */
  private void withFileUri(@NonNull FileSystemEntry entry, @NonNull FileUriAction action) {
    String path = entry.absolutePath();
    File file = toAppReadableFile(new File(path));
    if (!file.canRead()) {
      if (DeviceHelper.isDeviceRooted()) {
        openRootOnly(path, entry.name, action);
      } else {
        ToastKt.toast(R.string.cannot_open_root_only);
      }
      return;
    }
    try {
      action.run(FileProvider.getUriForFile(
          this, BuildConfig.APPLICATION_ID + ".provider", file), entry.name);
    } catch (IllegalArgumentException e) {
      Timber.e(e, "withFileUri: no FileProvider root for %s", file);
      ToastKt.toast(R.string.no_viewer_found);
    }
  }

  private void shareFile(Uri uri, String fileName) {
    Intent send = new Intent(Intent.ACTION_SEND);
    send.setType(mimeTypeFor(fileName));
    send.putExtra(Intent.EXTRA_STREAM, uri);
    send.setClipData(android.content.ClipData.newRawUri(fileName, uri));
    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    try {
      startActivity(Intent.createChooser(send, getString(R.string.menu_share)));
    } catch (ActivityNotFoundException e) {
      ToastKt.toast(R.string.no_viewer_found);
    }
  }

  private void copyPath(@NonNull FileSystemEntry entry) {
    android.content.ClipboardManager cm =
        (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
    cm.setPrimaryClip(android.content.ClipData.newPlainText(entry.name, entry.absolutePath()));
    if (Build.VERSION.SDK_INT < 33) {  // Android 13+ shows its own "copied" confirmation
      ToastKt.toast(R.string.path_copied);
    }
  }

  // ---- Press-and-hold menu --------------------------------------------------------

  /** Called (on the main thread) when an entry in the diagram is pressed and held. */
  public void showEntryMenu(@NonNull FileSystemEntry pressed) {
    if (fileSystemState == null) return;
    // "N small files" blocks stand for their directory, like Open does.
    final FileSystemEntry entry = pressed instanceof FileSystemEntrySmall ? pressed.parent : pressed;
    if (entry == null || entry instanceof FileSystemSpecial) return;  // free space / system data

    final boolean packageRelated = entry instanceof FileSystemPackage
        || entry.parent instanceof FileSystemPackage;
    final boolean realPath = entry instanceof FileSystemFile || entry instanceof FileSystemRoot;
    if (!packageRelated && !realPath) return;  // synthetic nodes such as "Apps"

    getWindow().getDecorView().performHapticFeedback(
        android.view.HapticFeedbackConstants.LONG_PRESS);

    final boolean isFile = entry.children == null;
    final ArrayList<String> labels = new ArrayList<>();
    final ArrayList<Runnable> actions = new ArrayList<>();
    labels.add(getString(R.string.button_show));
    actions.add(() -> view(entry));
    if (!packageRelated) {
      if (isFile) {
        labels.add(getString(R.string.menu_share));
        actions.add(() -> withFileUri(entry, this::shareFile));
      }
      labels.add(getString(R.string.menu_copy_path));
      actions.add(() -> copyPath(entry));
      // In search results a directory only shows the matching part of its content, so
      // deleting it would delete more than is visible: allow files only while searching.
      if (entry.isDeletable() && (isFile || !menu.isSearching())) {
        labels.add(getString(R.string.button_delete));
        actions.add(() -> requestDelete(entry));
      }
    }

    new AlertDialog.Builder(this)
        .setTitle(entry.name + " (" + entry.sizeString().trim() + ")")
        .setItems(labels.toArray(new String[0]), (d, which) -> actions.get(which).run())
        .show();
  }

  /**
   * Deletes with this app's own permissions where it can (existing confirmation + background
   * delete), otherwise — on a rooted device — with `su rm -rf` after an explicit confirmation.
   */
  private void requestDelete(@NonNull FileSystemEntry entry) {
    String abs = entry.absolutePath();
    File file = new File(abs);
    File parent = file.getParentFile();
    MountPoint mountPoint = MountPoint.getForKey(this, key);
    boolean restricted = abs.matches(".*/Android/(data|obb)(/.*)?");  // apps can't touch these
    boolean appCanDelete = mountPoint != null && !mountPoint.isRootRequired() && !restricted
        && file.exists() && parent != null && parent.canWrite();
    if (appCanDelete) {
      askForDeletion(entry);
    } else if (DeviceHelper.isDeviceRooted()) {
      confirmRootDelete(entry, abs);
    } else {
      ToastKt.toast(R.string.delete_needs_root);
    }
  }

  // Never deleted as root, nor anything inside them: system partitions and Android's
  // internal views of storage.
  private static final String[] ROOT_DELETE_PROTECTED_TREES = {
      "/system", "/system_ext", "/vendor", "/product", "/odm", "/apex", "/bootstrap-apex",
      "/proc", "/sys", "/dev", "/config", "/linkerconfig", "/debug_ramdisk", "/data_mirror",
      "/metadata", "/mnt/runtime", "/mnt/pass_through", "/mnt/user", "/mnt/installer",
      "/mnt/androidwritable",
  };
  // These directories (and their ancestors) are never deleted, though their content may be.
  private static final String[] ROOT_DELETE_PROTECTED_DIRS = {
      "/data/data", "/data/app", "/data/user", "/data/user_de", "/data/media", "/data/misc",
      "/data/system", "/data/system_ce", "/data/system_de", "/data/vendor", "/data/adb",
      "/data/local", "/mnt/media_rw", "/storage", "/storage/emulated", "/sdcard",
  };
  // Direct children of these are whole volumes or users (e.g. /data/media/0).
  private static final String[] ROOT_DELETE_VOLUME_PARENTS = {
      "/data/media", "/data/user", "/data/user_de", "/data/misc_ce", "/data/misc_de",
      "/data/system_ce", "/data/system_de", "/data/vendor_ce", "/data/vendor_de",
      "/mnt/media_rw", "/storage", "/storage/emulated",
  };

  /** Returns why {@code path} must not be deleted as root, or null if it may be. */
  private String rootDeleteRefusal(@NonNull String path) {
    if (!path.startsWith("/") || path.equals("/") || path.contains("/../")) {
      return getString(R.string.root_delete_reason_system);
    }
    for (String t : ROOT_DELETE_PROTECTED_TREES) {
      if (path.equals(t) || path.startsWith(t + "/")) {
        return getString(R.string.root_delete_reason_system);
      }
    }
    for (String d : ROOT_DELETE_PROTECTED_DIRS) {
      if (d.equals(path) || d.startsWith(path + "/")) {
        return getString(R.string.root_delete_reason_storage_root);
      }
    }
    String parent = path.substring(0, path.lastIndexOf('/'));
    if (parent.isEmpty()) return getString(R.string.root_delete_reason_system);  // /data, ...
    for (String v : ROOT_DELETE_VOLUME_PARENTS) {
      if (parent.equals(v)) return getString(R.string.root_delete_reason_storage_root);
    }
    return null;
  }

  private void confirmRootDelete(@NonNull final FileSystemEntry entry, @NonNull final String path) {
    String refusal = rootDeleteRefusal(path);
    if (refusal != null) {
      new AlertDialog.Builder(this)
          .setMessage(getString(R.string.root_delete_refused, path, refusal))
          .setPositiveButton(android.R.string.ok, null).show();
      return;
    }
    // Refuse paths containing a mount point (rm -rf would descend into it). Checked in the
    // global mount namespace, where the deletion runs.
    new Thread(() -> {
      String mounted = null;
      try {
        Process p = su("cat /proc/self/mounts");
        java.io.BufferedReader r =
            new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
        String line;
        while ((line = r.readLine()) != null) {
          String[] parts = line.split(" ");
          if (parts.length < 2) continue;
          String mp = parts[1].replace("\\040", " ");
          if (mp.equals(path) || mp.startsWith(path + "/")) {
            mounted = mp;
            break;
          }
        }
        p.waitFor();
      } catch (Exception e) {
        Timber.e(e, "confirmRootDelete: reading mounts failed");
        mounted = "?";
      }
      final String mountInside = mounted;
      handler.post(() -> {
        if (mountInside != null) {
          new AlertDialog.Builder(this)
              .setMessage(getString(R.string.root_delete_refused, path,
                  getString(R.string.root_delete_reason_mount, mountInside)))
              .setPositiveButton(android.R.string.ok, null).show();
          return;
        }
        new AlertDialog.Builder(this)
            .setTitle(R.string.root_delete_title)
            .setMessage(getString(R.string.root_delete_message, path, entry.sizeString().trim()))
            .setPositiveButton(R.string.button_delete, (d, w) -> runRootDelete(entry, path))
            .setNegativeButton(android.R.string.cancel, null)
            .show();
      });
    }).start();
  }

  @SuppressWarnings("deprecation")
  private void runRootDelete(@NonNull final FileSystemEntry entry, @NonNull final String path) {
    final android.app.ProgressDialog progress = new android.app.ProgressDialog(this);
    progress.setMessage(getString(R.string.deleting_path, path));
    progress.setIndeterminate(true);
    progress.setCancelable(false);
    progress.show();
    new Thread(() -> {
      boolean gone = false;
      try {
        su("rm -rf -- " + shellQuote(path)).waitFor();
        Process check = su("if [ -e " + shellQuote(path) + " ] || [ -L " + shellQuote(path)
            + " ]; then echo EXISTS; else echo GONE; fi");
        String line = new java.io.BufferedReader(
            new java.io.InputStreamReader(check.getInputStream())).readLine();
        check.waitFor();
        gone = "GONE".equals(line);
      } catch (Exception e) {
        Timber.e(e, "runRootDelete failed for %s", path);
      }
      final boolean success = gone;
      handler.post(() -> {
        if (progress.isShowing()) progress.dismiss();
        if (success) {
          fileSystemState.removeInRenderThread(entry);
          ToastKt.toast(getString(R.string.root_delete_done, path));
        } else {
          ToastKt.longToast(getString(R.string.root_delete_failed, path));
        }
      });
    }).start();
  }
  // ---- Opening root-only files ----------------------------------------------------
  // A viewer reads the file through this app's FileProvider, i.e. with this app's uid,
  // so files only root can read (/data/..., Android/data on the raw SD mount) can't be
  // shared directly. Instead the file is streamed through `su cat` into the app's own
  // cache dir (owned by the app, so no ownership/SELinux fixups) and that copy is opened.

  private static final long ROOT_COPY_CONFIRM_BYTES = 100L * 1024 * 1024;

  @NonNull
  private static String shellQuote(@NonNull String s) {
    return "'" + s.replace("'", "'\\''") + "'";
  }

  private static Process su(String command) throws IOException {
    return Runtime.getRuntime().exec(new String[] {"su", "--mount-master", "-c", command});
  }

  /** Prefer the zero-copy SD card view; fall back to copying via su. */
  private void openRootOnly(@NonNull final String path, @NonNull final String fileName,
                            @NonNull final FileUriAction action) {
    new Thread(() -> {
      final File direct = sdViewFile(path);
      handler.post(() -> {
        if (direct == null) {
          openViaRoot(path, fileName, action);
          return;
        }
        try {
          action.run(FileProvider.getUriForFile(
              this, BuildConfig.APPLICATION_ID + ".provider", direct), fileName);
        } catch (IllegalArgumentException e) {
          Timber.e(e, "openRootOnly: no FileProvider root for %s", direct);
          openViaRoot(path, fileName, action);
        }
      });
    }).start();
  }

  /**
   * Zero-copy access to a root-only file on a removable SD card (e.g. inside Android/data).
   *
   * <p>vold exposes each public volume through an sdcardfs view
   * {@code /mnt/pass_through/<user>/<uuid>} whose files have group {@code everybody}, which
   * every app is a member of, and SELinux type {@code sdcardfs}, which app domains may read.
   * Only its 0700 parent dir keeps apps out. So root bind-mounts that view (read-only) into
   * this app's own files dir, inside this process's mount namespace; the app — and through
   * FileProvider any viewer — can then read the original file directly.
   *
   * <p>Must run off the main thread (invokes su). Returns null if not applicable or it fails.
   */
  private File sdViewFile(@NonNull String path) {
    int userId = android.os.Process.myUid() / 100000;
    // volume = name of the pass-through view under /mnt/pass_through/<user>/, rest = path
    // relative to that view's root.
    String volume;
    String rest;
    String internalRaw = "/data/media/";
    String internalStorage = "/storage/emulated/";
    if (path.startsWith(internalRaw) || path.startsWith(internalStorage)) {
      // Internal storage: view "emulated" contains <user>/... like /data/media.
      volume = "emulated";
      rest = path.substring(path.startsWith(internalRaw)
          ? internalRaw.length() : internalStorage.length());
    } else {
      if (path.startsWith("/mnt/media_rw/")) {
        rest = path.substring("/mnt/media_rw/".length());
      } else if (path.startsWith("/storage/")) {
        rest = path.substring("/storage/".length());
      } else {
        return null;
      }
      int slash = rest.indexOf('/');
      if (slash <= 0) return null;
      volume = rest.substring(0, slash);  // SD card uuid
      rest = rest.substring(slash + 1);
      if (volume.equals("self")) return null;
    }

    // Use the /data/data form: it's the path the mount is recorded under, so the
    // read-only remount below finds it.
    String mountDir = "/data/data/" + getPackageName() + "/files/sdview/" + volume;
    File target = new File(mountDir, rest);
    if (target.canRead()) return target;  // already mounted in this process

    //noinspection ResultOfMethodCallIgnored
    new File(mountDir).mkdirs();
    int pid = android.os.Process.myPid();
    String src = "/mnt/pass_through/" + userId + "/" + volume;
    String ns = "nsenter -t " + pid + " -m -- ";
    try {
      // toybox's `mount -o remount,bind,ro` resolves the bind back to its source mount and
      // fails with EBUSY, and it may report EBUSY on the bind itself even though it worked.
      // So: bind, then make it read-only with Magisk's busybox (toybox as fallback), and
      // judge success only by whether the file is readable afterwards.
      String ro = "-o remount,bind,ro " + shellQuote(mountDir);
      Process p = su(ns + "mount --bind " + shellQuote(src) + " " + shellQuote(mountDir) + "; "
          + ns + "/data/adb/magisk/busybox mount " + ro + " || " + ns + "mount " + ro);
      int rc = p.waitFor();
      Timber.d("sdViewFile: bind %s -> %s rc=%d", src, mountDir, rc);
    } catch (Exception e) {
      Timber.e(e, "sdViewFile: mount failed");
      return null;
    }
    return target.canRead() ? target : null;
  }

  private void openViaRoot(@NonNull final String path, @NonNull final String fileName,
                           @NonNull final FileUriAction action) {
    new Thread(() -> {
      long size = -1;
      try {
        Process p = su("stat -c %s " + shellQuote(path));
        java.io.BufferedReader r =
            new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
        String line = r.readLine();
        p.waitFor();
        if (line != null) size = Long.parseLong(line.trim());
      } catch (Exception e) {
        Timber.e(e, "openViaRoot: stat failed for %s", path);
      }
      final long fileSize = size;
      handler.post(() -> {
        if (fileSize < 0) {
          ToastKt.toast(R.string.cannot_open_root_only);
          return;
        }
        File cacheDir = getCacheDir();
        if (cacheDir.getUsableSpace() < fileSize + 50L * 1024 * 1024) {
          ToastKt.toast(R.string.root_copy_no_space);
          return;
        }
        if (fileSize < ROOT_COPY_CONFIRM_BYTES) {
          copyViaRootAndOpen(path, fileName, fileSize, action);
        } else {
          new AlertDialog.Builder(this)
              .setMessage(getString(R.string.root_copy_confirm, fileName,
                  android.text.format.Formatter.formatShortFileSize(this, fileSize)))
              .setPositiveButton(R.string.root_copy_open,
                  (d, w) -> copyViaRootAndOpen(path, fileName, fileSize, action))
              .setNegativeButton(android.R.string.cancel, null)
              .show();
        }
      });
    }).start();
  }

  @SuppressWarnings("deprecation")
  private void copyViaRootAndOpen(final String path, final String fileName, final long size,
                                  final FileUriAction action) {
    final File dir = new File(getCacheDir(), "root_view");
    final File dst = new File(dir, fileName);
    final android.app.ProgressDialog progress = new android.app.ProgressDialog(this);
    progress.setMessage(getString(R.string.root_copy_progress, fileName));
    progress.setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL);
    progress.setMax(100);
    final Process[] proc = new Process[1];
    final boolean[] cancelled = {false};
    progress.setOnCancelListener(d -> {
      cancelled[0] = true;
      if (proc[0] != null) proc[0].destroy();
    });
    progress.show();

    new Thread(() -> {
      boolean ok = false;
      try {
        // Keep at most one copy around: clear the previous one first.
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) //noinspection ResultOfMethodCallIgnored
          f.delete();
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        proc[0] = su("cat " + shellQuote(path));
        long copied = 0;
        try (java.io.InputStream in = proc[0].getInputStream();
             java.io.OutputStream out = new java.io.FileOutputStream(dst)) {
          byte[] buf = new byte[1 << 16];
          int n;
          int lastPct = -1;
          while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            copied += n;
            final int pct = size > 0 ? (int) (copied * 100 / size) : 0;
            if (pct != lastPct) {
              lastPct = pct;
              handler.post(() -> progress.setProgress(pct));
            }
          }
        }
        ok = proc[0].waitFor() == 0 && copied == size && !cancelled[0];
      } catch (Exception e) {
        Timber.e(e, "copyViaRootAndOpen: copy failed for %s", path);
      }
      final boolean success = ok;
      handler.post(() -> {
        if (progress.isShowing()) progress.dismiss();
        if (cancelled[0]) {
          //noinspection ResultOfMethodCallIgnored
          dst.delete();
          return;
        }
        if (!success) {
          //noinspection ResultOfMethodCallIgnored
          dst.delete();
          ToastKt.toast(R.string.cannot_open_root_only);
          return;
        }
        try {
          Uri uri = FileProvider.getUriForFile(
              this, BuildConfig.APPLICATION_ID + ".provider", dst);
          action.run(uri, fileName);
        } catch (IllegalArgumentException e) {
          Timber.e(e, "copyViaRootAndOpen: no FileProvider root for %s", dst);
          ToastKt.toast(R.string.no_viewer_found);
        }
      });
    }).start();
  }

  public void rescan() {
    LoadFiles(DiskUsage.this, (newRoot, isCached) -> fileSystemState.startZoomAnimationInRenderThread(newRoot, !isCached, false), true);
  }

  public void finishOnBack() {
    if (!menu.readyToFinish()) {
      return;
    }
    Bundle outState = new Bundle();
    onSaveInstanceState(outState);
    Intent result = new Intent();
    result.putExtra(DiskUsage.STATE_KEY, outState);
    result.putExtra(DiskUsage.KEY_KEY, key);
    setResult(0, result);
    finish();
  }

  public void setSelectedEntity(FileSystemEntry position) {
    menu.update(position);
    setTitle(getString(R.string.title_for_path, position.toTitleString()));
  }

  @Override
  public boolean onOptionsItemSelected(@NonNull MenuItem item) {
    if (item.getItemId() == android.R.id.home) {
      finishOnBack();
    }
      return super.onOptionsItemSelected(item);
  }

  @Override
  protected void onSaveInstanceState(@NonNull Bundle outState) {
    super.onSaveInstanceState(outState);
    if (fileSystemState == null) return;

    fileSystemState.killRenderThread();
    fileSystemState.saveState(outState);
    menu.onSaveInstanceState(outState);
  }

  @Override
  protected void onRestoreInstanceState(@NonNull final Bundle inState) {
    Timber.d("DiskUsage.onRestoreInstanceState(), rootPath = %s", inState.getString(KEY_KEY));

    if (fileSystemState != null)
      fileSystemState.restoreStateInRenderThread(inState);
    else {
      afterLoadAction.add(() -> fileSystemState.restoreStateInRenderThread(inState));
    }

    menu.onRestoreInstanceState(inState);
  }

  public interface AfterLoad {
    void run(FileSystemSuperRoot root, boolean isCached);
  }

  public Handler handler = new Handler();

  static abstract class MemoryClass {
    abstract int maxHeap();

    @NonNull
    @Contract("_ -> new")
    static MemoryClass getInstance(DiskUsage diskUsage) {
      return diskUsage.new MemoryClassDetected();
    }
  }

  class MemoryClassDetected extends MemoryClass {
    @Override
    int maxHeap() {
      ActivityManager manager = (ActivityManager) DiskUsage.this.getSystemService(Context.ACTIVITY_SERVICE);
      return manager.getMemoryClass() * 1024 * 1024;
    }
  }
  MemoryClass memoryClass = MemoryClass.getInstance(this);

  private int getMemoryQuota() {
    int totalMem = memoryClass.maxHeap();
    int numMountPoints = MountPoint.getMountPoints(this).size();
    return totalMem / (numMountPoints + 1);
  }

  public static class FileSystemStats {
    final long blockSize;
    final long freeBlocks;
    final long busyBlocks;
    final long totalBlocks;

    public FileSystemStats(@NonNull MountPoint mountPoint) {
      StatFsSource stats = null;
      try {
        stats = new StatFsSourceImpl(mountPoint.getRoot());
      } catch (IllegalArgumentException e) {
        Timber.e(e, "Failed to get filesystem stats for " + mountPoint.getRoot());
      }
      if (stats != null) {
        blockSize = stats.getBlockSizeLong();
        freeBlocks = stats.getAvailableBlocksLong();
        totalBlocks = stats.getBlockCountLong();
        busyBlocks = totalBlocks - freeBlocks;
      } else {
        freeBlocks = totalBlocks = busyBlocks = 0;
        blockSize = 512;
      }
    }
    public String formatUsageInfo() {
      if (totalBlocks == 0) return "Used <no information>";
      return String.format("Used %s of %s",
          FileSystemEntry.calcSizeString(busyBlocks * blockSize),
          FileSystemEntry.calcSizeString(totalBlocks * blockSize));
    }
  }

  public interface ProgressGenerator {
    FileSystemEntry lastCreatedFile();
    long pos();
  }

  Runnable makeProgressUpdater(final ProgressGenerator scanner,
      final FileSystemStats stats) {
    return new Runnable() {
      private FileSystemEntry file;
      @Override
      public void run() {
        ScanProgressDialog dialog = getPersistantState().loading;
        if (dialog != null) {
          dialog.setMax(stats.busyBlocks);
          FileSystemEntry lastFile = scanner.lastCreatedFile();

          if (lastFile != file) {
            dialog.setProgress(scanner.pos(), lastFile);
          }
          file = lastFile;
        }
        handler.postDelayed(this, 50);
      }
    };
  }

  @Override
  FileSystemSuperRoot scan() throws IOException, InterruptedException {
    final MountPoint mountPoint = MountPoint.getForKey(this, key);
    final FileSystemStats stats = new FileSystemStats(mountPoint);
    int heap = getMemoryQuota();

    FileSystemEntry rootElement;
    Runnable progressUpdater;
    try {
      final NativeScanner scanner = new NativeScanner(this, stats.blockSize, stats.busyBlocks, heap);
      progressUpdater = makeProgressUpdater(scanner, stats);
      handler.post(progressUpdater);
      rootElement = scanner.scan(mountPoint);
      handler.removeCallbacks(progressUpdater);
    } catch (RuntimeException e) {
      Timber.e(e, "NativeScanner failed for %s, falling back to Java scanner", mountPoint.getRoot());
      final Scanner scanner = new Scanner(20, stats.blockSize, stats.busyBlocks, heap);
      progressUpdater = makeProgressUpdater(scanner, stats);
      handler.post(progressUpdater);
      rootElement = scanner.scan(LegacyFileImpl.createRoot(mountPoint.getRoot()));
      handler.removeCallbacks(progressUpdater);
    }

    ArrayList<FileSystemEntry> entries = new ArrayList<>();

    if (rootElement.children != null) {
      Collections.addAll(entries, rootElement.children);
    }

    if (mountPoint.hasApps()) {
      FileSystemRoot media = (FileSystemRoot) FileSystemRoot.makeNode(
          getString(R.string.graph_media), mountPoint.getRoot(), false).setChildren(entries.toArray(new FileSystemEntry[0]),
              stats.blockSize);
      entries = new ArrayList<>();
      entries.add(media);

      FileSystemEntry[] appList = loadApps2SD(stats.blockSize);
      if (appList != null) {
        moveAppData(appList, media, stats.blockSize);
        FileSystemEntry apps = FileSystemEntry.makeNode(null, getString(R.string.graph_apps)).setChildren(appList, stats.blockSize);
        entries.add(apps);
      }
    }

    long visibleBlocks = 0;
    for (FileSystemEntry e : entries) {
      visibleBlocks += e.getSizeInBlocks();
    }

    long systemBlocks = stats.totalBlocks - stats.freeBlocks - visibleBlocks;
    Collections.sort(entries, FileSystemEntry.COMPARE);
    if (systemBlocks > 0) {
      entries.add(new FileSystemSystemSpace(getString(R.string.graph_system_data), systemBlocks * stats.blockSize, stats.blockSize));
      entries.add(new FileSystemFreeSpace(getString(R.string.graph_free_space), stats.freeBlocks * stats.blockSize, stats.blockSize));
    } else {
      long freeBlocks = stats.freeBlocks + systemBlocks;
      if (freeBlocks > 0) {
        entries.add(new FileSystemFreeSpace(getString(R.string.graph_free_space), freeBlocks * stats.blockSize, stats.blockSize));
      }
    }

    rootElement = FileSystemRoot.makeNode(mountPoint.getTitle(), mountPoint.getRoot(), false)
        .setChildren(entries.toArray(new FileSystemEntry[0]), stats.blockSize);
    FileSystemSuperRoot newRoot = new FileSystemSuperRoot(stats.blockSize);
    newRoot.setChildren(new FileSystemEntry[] { rootElement }, stats.blockSize);
    return newRoot;
  }

  protected FileSystemEntry[] loadApps2SD(long blockSize) {
    try {
      return (new Apps2SDLoader(this).load(blockSize));
    } catch (Throwable t) {
      Timber.e(t, "loadApps2SD: Problem loading apps2sd info");
      return null;
    }
  }

  void moveIntoPackage(FileSystemPackage pkg,
                       @NonNull FileSystemRoot root,
                       String path, String newName,
                       FileSystemPackage.ChildType type,
                       long blockSize) {
    FileSystemEntry e = root.getByAbsolutePath(path);
    if (e != null) {
      e.remove(blockSize);
      FileSystemRoot newRoot = FileSystemRoot.makeNode(newName, path, true);
      newRoot.setChildren(e.children, blockSize);
      pkg.addPublicChild(newRoot, type, blockSize);
    }
  }

  void moveAppData(@NonNull FileSystemEntry[] apps, FileSystemRoot media, long blockSize) {
    String diskusage = "com.google.android.diskusage";
    for (FileSystemEntry a : apps) {
      FileSystemPackage app = (FileSystemPackage)  a;
      try {
        String cacheDir = getCacheDir().getCanonicalPath().replaceAll(diskusage, app.pkg);
        moveIntoPackage(app, media, cacheDir, "Cache", FileSystemPackage.ChildType.CACHE, blockSize);
      } catch (IOException ignored) {
      }
    }
    for (FileSystemEntry a : apps) {
      FileSystemPackage app = (FileSystemPackage)  a;
      try {
        String dir = getCodeCacheDir().getCanonicalPath().replaceAll(diskusage, app.pkg);
        moveIntoPackage(app, media, dir, "CodeCache", FileSystemPackage.ChildType.CACHE, blockSize);
      } catch (IOException ignored) {
      }
    }
    for (FileSystemEntry a : apps) {
      FileSystemPackage app = (FileSystemPackage)  a;
      try {
        String dir = getExternalCacheDir().getCanonicalPath().replaceAll(diskusage, app.pkg);
        moveIntoPackage(app, media, dir, "ExternalCache", FileSystemPackage.ChildType.CACHE, blockSize);
      } catch (IOException ignored) {
      }
    }
    for (FileSystemEntry a : apps) {
      FileSystemPackage app = (FileSystemPackage)  a;
      try {
        String dir = getDataDir().getCanonicalPath().replaceAll(diskusage, app.pkg);
        moveIntoPackage(app, media, dir, "Data", FileSystemPackage.ChildType.DATA, blockSize);
      } catch (IOException ignored) {
      }
    }
    for (FileSystemEntry a : apps) {
      FileSystemPackage app = (FileSystemPackage)  a;
      try {
        String dir = getFilesDir().getCanonicalPath().replaceAll(diskusage, app.pkg);
        moveIntoPackage(app, media, dir, "InternalFiles", FileSystemPackage.ChildType.DATA, blockSize);
      } catch (IOException ignored) {
      }
    }

    for (FileSystemEntry a : apps) {
      FileSystemPackage app = (FileSystemPackage)  a;
      try {
        String dir = getExternalFilesDir(null).getCanonicalPath().replaceAll(diskusage, app.pkg);
        moveIntoPackage(app, media, dir, "Files", FileSystemPackage.ChildType.DATA, blockSize);
      } catch (IOException ignored) {
      }
    }
    for (FileSystemEntry a : apps) {
      FileSystemPackage app = (FileSystemPackage)  a;
      try {
        for (File mediaDir : getExternalMediaDirs()) {
          String dir = mediaDir.getCanonicalPath().replaceAll(diskusage, app.pkg);
          moveIntoPackage(app, media, dir, "MediaFiles", FileSystemPackage.ChildType.DATA, blockSize);
        }
      } catch (IOException ignored) {
      }
    }
    for (FileSystemEntry a : apps) {
      FileSystemPackage app = (FileSystemPackage)  a;
      try {
        for (File mediaDir : getObbDirs()) {
          String dir = mediaDir.getCanonicalPath().replaceAll(diskusage, app.pkg);
          moveIntoPackage(app, media, dir, "Obb", FileSystemPackage.ChildType.CODE, blockSize);
        }
      } catch (IOException ignored) {
      }
    }

    for (FileSystemEntry a : apps) {
      FileSystemPackage app = (FileSystemPackage)  a;
      app.applyFilter(blockSize);
    }
    Arrays.sort(apps, FileSystemEntry.COMPARE);
  }

  @Override
  public String getKey() {
    return key;
  }

  public void searchRequest() {
    menu.searchRequest();
  }
}
