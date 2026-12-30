package dev.foliate.hooks.zmenu.menu;

import dev.foliate.core.message.MessageService;
import dev.foliate.core.scheduler.Schedulers;
import fr.maxlego08.menu.api.ZMenuKeys;
import fr.maxlego08.menu.api.exception.InventoryException;
import fr.maxlego08.menu.api.menu.Menu;
import fr.maxlego08.menu.api.menu.MenuService;
import java.io.Serial;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

/**
 * The plugin's menus in zMenu. Each menu is a YAML file under {@code inventories/} that
 * administrators can edit; the defaults are copied from the jar on first start.
 *
 * <p>To add a menu, drop its file in {@code src/main/resources/inventories/} and add its name to
 * {@link #MENUS}.
 *
 * <p>A menu is looked up in zMenu each time it is opened, by this plugin and its file name, never
 * kept as an object: {@code /zm reload inventory <name>} replaces it with a new one and deletes the
 * one loaded here.
 */
public final class Menus {

    /** File names under {@code inventories/}, without the extension. */
    private static final List<String> MENUS = List.of("example");

    private final Plugin plugin;
    private final Schedulers schedulers;
    private final MessageService messages;
    private final Duration reloadTimeout;
    private volatile @Nullable MenuService manager;

    /** @param reloadTimeout how long a reload waits for the global region to swap the menus */
    public Menus(Plugin plugin, Schedulers schedulers, MessageService messages, Duration reloadTimeout) {
        this.plugin = plugin;
        this.schedulers = schedulers;
        this.messages = messages;
        this.reloadTimeout = reloadTimeout;
    }

    /** Loads every menu into zMenu. */
    public void load(MenuService manager) throws MenuException {
        // Set before loading: if a menu fails, unload() is called and removes those that loaded.
        this.manager = manager;
        loadAll(manager);
    }

    /** Loads the menus again. One whose file is invalid stays as it was. */
    public void reload() throws MenuException {
        MenuService manager = this.manager;
        if (manager == null) {
            return;
        }
        // Loading a menu fires a zMenu event, which the server only accepts from a tick thread:
        // do the swap on the global region and wait for it here, off the tick threads. Whoever
        // claims the swap first decides: the task, which then does it, or this thread giving up
        // (timeout, interruption), which then means it never happens. Checking a flag instead
        // would let a task that read it just before we gave up swap the menus after the reload
        // was reported as failed.
        AtomicBoolean claimed = new AtomicBoolean();
        CompletableFuture<Void> swap = schedulers.global().run(() -> {
            if (claimed.compareAndSet(false, true)) {
                swapMenus(manager);
            }
        });
        try {
            try {
                swap.get(reloadTimeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                if (claimed.compareAndSet(false, true)) {
                    throw new MenuException("the server was too busy to reload the menus, try again", e);
                }
                // The swap started in time and is running on a tick thread: its outcome is the
                // reload's. It ends with its tick, so this cannot hang.
                swap.get();
            }
        } catch (ExecutionException e) {
            throw swapFailure(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (claimed.compareAndSet(false, true)) {
                throw new MenuException("interrupted before the menus were reloaded: nothing changed", e);
            }
            // The swap is already running on a tick thread, which the interrupt cannot stop: wait
            // for it, so that the module is never disabled while it is still registering menus.
            // Its outcome is the reload's. It ends with its tick, so this cannot hang.
            try {
                swap.join();
            } catch (CompletionException failed) {
                throw swapFailure(failed.getCause());
            }
        }
    }

    /** The failure of the swap task, as the reload reports it. */
    private static MenuException swapFailure(@Nullable Throwable cause) {
        if (cause instanceof MenuLoadFailure failure) {
            return failure.asMenuException();
        }
        throw new IllegalStateException(cause);
    }

    /** Takes the menus out of zMenu. */
    public void unload() {
        MenuService manager = this.manager;
        if (manager != null) {
            // Forgotten before they are deleted: when the plugin is disabled while the server
            // runs, a player may be opening a menu on their own thread right now, and from here on
            // is told menus are unavailable instead. Deleting only touches zMenu's registry.
            this.manager = null;
            manager.deleteInventories(plugin);
        }
    }

    /**
     * Opens a menu. Safe to call from any thread: the menu is opened from the player's own region.
     * The player is told when the menu does not exist or menus are not loaded.
     *
     * @param menu the file name of the menu under {@code inventories/}, without the extension
     */
    public void open(Player player, String menu) {
        // Dropped when the player has left: nothing to open.
        schedulers.entity(player).executeOrDrop(() -> {
            MenuService manager = this.manager;
            if (manager == null) {
                messages.send(player, "zmenu.unavailable");
                return;
            }
            // As zMenu has it now, which a /zm reload may have replaced since it was loaded.
            Optional<Menu> current = MENUS.contains(menu)
                    ? manager.getInventory(ZMenuKeys.fileKey(plugin.getName(), menu))
                    : Optional.empty();
            if (current.isPresent()) {
                manager.open(player, current.get());
            } else {
                messages.send(player, "zmenu.unknown", Placeholder.unparsed("menu", menu));
            }
        });
    }

    /**
     * Replaces the menus with freshly loaded ones. One whose file is invalid stays as it was, and
     * the others are replaced all the same. Must run on a tick thread.
     */
    void swapMenus(MenuService manager) {
        try {
            loadAll(manager);
        } catch (MenuException e) {
            throw new MenuLoadFailure(e);
        }
    }

    /**
     * Loads every menu, and only then fails, naming every file that is invalid. zMenu itself puts a
     * menu in the place of the one of the same file, once it has read it: deleting those loaded
     * before a failure would leave players without the menus they had. A menu it does not load,
     * without an error, is one it does not have any more: its file turns it off, or needs
     * something zMenu does not find, which zMenu then says in the console.
     */
    private void loadAll(MenuService manager) throws MenuException {
        List<String> invalid = new ArrayList<>();
        Exception cause = null;
        for (String menu : MENUS) {
            String file = "inventories/" + menu + ".yml";
            try {
                if (manager.loadInventoryOrSaveResource(plugin, file) == null) {
                    manager.deleteInventory(ZMenuKeys.fileKey(plugin.getName(), menu));
                }
            } catch (InventoryException | RuntimeException e) {
                invalid.add(file + " could not be loaded: " + e.getMessage());
                cause = cause == null ? e : cause;
            }
        }
        if (cause != null) {
            throw new MenuException(String.join("; ", invalid), cause);
        }
    }

    /** Carries a {@link MenuException} out of the task that runs on the global region. */
    private static final class MenuLoadFailure extends RuntimeException {

        @Serial
        private static final long serialVersionUID = 1L;

        MenuLoadFailure(MenuException cause) {
            super(cause);
        }

        MenuException asMenuException() {
            return (MenuException) Objects.requireNonNull(getCause());
        }
    }
}
