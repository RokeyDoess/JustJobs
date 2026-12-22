package io.github.rokeydoess.justjobs;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.Test;

class CurrencyDisplayTest {
    public interface RichPlugin extends Plugin {
        Component formatCurrency(BigDecimal value);
    }

    private RegisteredServiceProvider<Economy> provider(String name, Class<? extends Plugin> owner) {
        return provider(name, owner, 2);
    }

    private RegisteredServiceProvider<Economy> provider(String name, Class<? extends Plugin> owner, int digits) {
        var loader = getClass().getClassLoader();
        var plugin = (Plugin) Proxy.newProxyInstance(loader, new Class<?>[]{owner}, (proxy, method, args) -> switch (method.getName()) {
            case "getName" -> name;
            case "isEnabled" -> true;
            case "formatCurrency" -> {
                var amount = (BigDecimal) args[0];
                if (amount.signum() < 0) throw new IllegalArgumentException();
                yield Component.text(amount.movePointRight(2).toPlainString() + "c", NamedTextColor.RED);
            }
            default -> throw new AssertionError(method);
        });
        var economy = (Economy) Proxy.newProxyInstance(loader, new Class<?>[]{Economy.class}, (proxy, method, args) -> switch (method.getName()) {
            case "isEnabled" -> true;
            case "fractionalDigits" -> digits;
            case "format" -> "$" + args[0];
            default -> throw new AssertionError(method);
        });
        return new RegisteredServiceProvider<>(Economy.class, economy, ServicePriority.Normal, plugin);
    }

    @Test void wholeModeTruncatesOnlyTheDisplayAndKeepsColors() {
        var core = provider("RokeyCore", RichPlugin.class);
        var rate = new BigDecimal("0.032");
        assertEquals(Component.text("3c", NamedTextColor.RED), VaultPayments.format(core, rate, true));
        assertEquals(Component.text("3.2c", NamedTextColor.RED), VaultPayments.format(core, rate, false));
        assertEquals(Component.text("3c", NamedTextColor.RED), VaultPayments.format(core, new BigDecimal("0.0399"), true));
        assertEquals(Component.text("0c", NamedTextColor.RED), VaultPayments.format(core, new BigDecimal("0.000"), true));
        assertEquals(Component.text("<").append(Component.text("1c", NamedTextColor.RED)),
                VaultPayments.format(core, new BigDecimal("0.006"), true));
    }

    @Test void wholeModeUsesTheActiveProvidersSmallestUnit() {
        var rate = new BigDecimal("1.2349");
        assertEquals(Component.text("$1.0"), VaultPayments.format(provider("Other", Plugin.class, 0), rate, true));
        assertEquals(Component.text("$1.234"), VaultPayments.format(provider("Other", Plugin.class, 3), rate, true));
        assertEquals(Component.text("$1.2349"), VaultPayments.format(provider("Other", Plugin.class, -1), rate, true));
        assertEquals(Component.text("$1.23"), VaultPayments.format(provider("RokeyCore", Plugin.class), rate, true));
    }

    @Test void rendersExactRatesOnlyForTheActiveRokeyCoreProvider() {
        var rate = new BigDecimal("0.432");
        var core = provider("RokeyCore", RichPlugin.class);
        assertEquals(Component.text("43.2c", NamedTextColor.RED), VaultPayments.format(core, rate, false));
        assertEquals(Component.text("$0.432"), VaultPayments.format(provider("Other", RichPlugin.class), rate, false));
        assertEquals(Component.text("43.2c", NamedTextColor.RED), VaultPayments.format(core, rate, false));
        var fine = new BigDecimal("0.1234567890123456789");
        assertEquals(Component.text("12.34567890123456789c", NamedTextColor.RED), VaultPayments.format(core, fine, false));
    }

    @Test void fallsBackOnOlderVersionsAndFormattingFailures() {
        var amount = new BigDecimal("-0.01");
        assertEquals(Component.text("$-0.01"), VaultPayments.format(provider("RokeyCore", Plugin.class), amount, false));
        assertEquals(Component.text("$-0.01"), VaultPayments.format(provider("RokeyCore", RichPlugin.class), amount, false));
        assertNull(VaultPayments.format(null, amount, false));
    }
}
