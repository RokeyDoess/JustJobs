package io.github.rokeydoess.justjobs;

import net.kyori.adventure.text.Component;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;

final class VaultPayments {
    private final JustJobsPlugin plugin;
    private record Pending(Economy provider, BigDecimal before) { }
    private final java.util.Map<String, Pending> uncertain = new java.util.HashMap<>();
    VaultPayments(JustJobsPlugin plugin) { this.plugin = plugin; }
    private Economy provider() {
        var registration = Bukkit.getServicesManager().getRegistration(Economy.class);
        return registration == null ? null : registration.getProvider();
    }
    boolean available() {
        try { var economy = provider(); return economy != null && economy.isEnabled(); }
        catch (RuntimeException e) { return false; }
    }

    // Cache only the optional API lookup. The registered provider can change at runtime.
    private static final ClassValue<Optional<Method>> FORMATTER = new ClassValue<>() {
        @Override protected Optional<Method> computeValue(Class<?> type) {
            try { return Optional.of(type.getMethod("formatCurrency", BigDecimal.class)); }
            catch (NoSuchMethodException e) { return Optional.empty(); }
        }
    };

    Component format(BigDecimal amount) {
        boolean whole = "whole".equals(plugin.settings().getString("display.currency-precision", "whole"));
        return format(Bukkit.getServicesManager().getRegistration(Economy.class), amount, whole);
    }

    static Component format(RegisteredServiceProvider<Economy> registration, BigDecimal amount, boolean whole) {
        try {
            if (registration == null || !registration.getProvider().isEnabled()) return null;
            // Work in Vault units. With RokeyCore, two decimal places in silver make one copper.
            int digits = whole ? registration.getProvider().fractionalDigits() : -1;
            if (digits < 0 || amount.scale() <= digits) return render(registration, amount);
            var displayed = amount.setScale(digits, RoundingMode.DOWN);
            if (displayed.signum() != 0 || amount.signum() == 0) return render(registration, displayed);

            // Keep nonzero rewards distinguishable from a zero payout.
            var unit = render(registration, displayed.ulp().multiply(BigDecimal.valueOf(amount.signum())));
            return unit == null ? null : Component.text(amount.signum() > 0 ? "<" : ">").append(unit);
        } catch (RuntimeException e) { return null; }
    }

    private static Component render(RegisteredServiceProvider<Economy> registration, BigDecimal amount) {
        var owner = registration.getPlugin();
        if ("RokeyCore".equals(owner.getName()) && owner.isEnabled()) {
            var formatter = FORMATTER.get(owner.getClass());
            if (formatter.isPresent()) {
                try {
                    if (formatter.get().invoke(owner, amount) instanceof Component result) return result;
                } catch (ReflectiveOperationException ignored) { /* Use the standard Vault formatter. */ }
            }
        }
        double value = amount.doubleValue();
        if (!Double.isFinite(value)) return null;
        if (BigDecimal.valueOf(value).compareTo(amount) != 0) return null;
        String formatted = registration.getProvider().format(value);
        return formatted == null || formatted.isBlank() ? null : Component.text(formatted);
    }

    BigDecimal payable(BigDecimal pending) {
        try {
            var economy = provider();
            if (economy == null || !economy.isEnabled()) return BigDecimal.ZERO;
            return Money.payable(pending, plugin.settings().getBoolean("economy.whole-number-payouts", true), economy.fractionalDigits());
        } catch (RuntimeException e) { return BigDecimal.ZERO; }
    }
    BigDecimal preview(BigDecimal pending) {
        int digits = -1;
        try {
            var economy = provider();
            if (economy != null && economy.isEnabled()) digits = economy.fractionalDigits();
        } catch (RuntimeException ignored) { }
        return Money.payable(pending, plugin.settings().getBoolean("economy.whole-number-payouts", true), digits);
    }
    PaymentDelivery.Result deposit(DataStore.Payment payment) {
        try {
            var economy = provider();
            var pending = uncertain.get(payment.id());
            if (economy == null || !economy.isEnabled()) return new PaymentDelivery.Result(BigDecimal.ZERO, null, pending == null);
            if (pending != null && pending.provider() != economy) return new PaymentDelivery.Result(BigDecimal.ZERO, pending.before(), false);
            var player = Bukkit.getOfflinePlayer(payment.player());
            if (pending == null && !economy.hasAccount(player) && !economy.createPlayerAccount(player))
                return new PaymentDelivery.Result(BigDecimal.ZERO, null, true);
            var account = new PaymentDelivery.Account() {
                public BigDecimal balance() { return BigDecimal.valueOf(economy.getBalance(player)); }
                public boolean deposit(BigDecimal amount) {
                    var result = economy.depositPlayer(player, amount.doubleValue());
                    return result != null && result.transactionSuccess();
                }
            };
            var result = pending == null ? PaymentDelivery.deliver(account, payment.amount())
                    : PaymentDelivery.reconcile(account, payment.amount(), pending.before());
            if (result.complete()) uncertain.remove(payment.id());
            else uncertain.put(payment.id(), new Pending(economy, result.before()));
            return result;
        } catch (RuntimeException e) { return new PaymentDelivery.Result(BigDecimal.ZERO, null, !uncertain.containsKey(payment.id())); }
    }
}
