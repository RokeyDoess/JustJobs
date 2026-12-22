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
            case "format" -> "$" + args[0];
            default -> throw new AssertionError(method);
        });
        return new RegisteredServiceProvider<>(Economy.class, economy, ServicePriority.Normal, plugin);
    }

    @Test void rendersExactRatesOnlyForTheActiveRokeyCoreProvider() {
        var rate = new BigDecimal("0.432");
        var core = provider("RokeyCore", RichPlugin.class);
        assertEquals(Component.text("43.2c", NamedTextColor.RED), VaultPayments.format(core, rate));
        assertEquals(Component.text("$0.432"), VaultPayments.format(provider("Other", RichPlugin.class), rate));
        assertEquals(Component.text("43.2c", NamedTextColor.RED), VaultPayments.format(core, rate));
        var fine = new BigDecimal("0.1234567890123456789");
        assertEquals(Component.text("12.34567890123456789c", NamedTextColor.RED), VaultPayments.format(core, fine));
    }

    @Test void fallsBackOnOlderVersionsAndFormattingFailures() {
        var amount = new BigDecimal("-0.01");
        assertEquals(Component.text("$-0.01"), VaultPayments.format(provider("RokeyCore", Plugin.class), amount));
        assertEquals(Component.text("$-0.01"), VaultPayments.format(provider("RokeyCore", RichPlugin.class), amount));
        assertNull(VaultPayments.format(null, amount));
    }
}
