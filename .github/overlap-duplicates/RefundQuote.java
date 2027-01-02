import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

public class RefundQuote {

  static final String BILLING = "com.sairo.be.domain.billing.";
  static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
  static final long OFFICE = 1;
  static final long SUBSCRIPTION = 2;
  static final long INVOICE = 3;

  static final class Version {
    final ClassLoader loader;
    Object saved;

    Version(String folder) throws Exception {
      List<URL> urls = new ArrayList<>();
      urls.add(new File(folder, "BOOT-INF/classes/").toURI().toURL());
      for (File jar : new File(folder, "BOOT-INF/lib").listFiles()) {
        urls.add(jar.toURI().toURL());
      }
      loader = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
    }

    Class<?> type(String name) throws Exception {
      return Class.forName(BILLING + name, true, loader);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    Object constant(String name, String value) throws Exception {
      return Enum.valueOf((Class) type(name), value);
    }

    Object blank(String name) throws Exception {
      var constructor = type(name).getDeclaredConstructor();
      constructor.setAccessible(true);
      return constructor.newInstance();
    }

    void set(Object target, String name, Object value) throws Exception {
      Field field = target.getClass().getDeclaredField(name);
      field.setAccessible(true);
      field.set(target, value);
    }

    Object invoice(Instant start, Instant end, Instant paidAt, Instant serviceEnd) throws Exception {
      Object invoice = blank("entity.BillingInvoice");
      set(invoice, "id", INVOICE);
      set(invoice, "officeId", OFFICE);
      set(invoice, "subscriptionId", SUBSCRIPTION);
      set(invoice, "invoiceKind", "SUBSCRIPTION");
      set(invoice, "billingPeriodStart", start);
      set(invoice, "billingPeriodEnd", end);
      set(invoice, "amount", 29500L);
      set(invoice, "status", constant("entity.InvoiceStatus", "PAID"));
      set(invoice, "paidAt", paidAt);
      if (serviceEnd != null) {
        set(invoice, "servicePeriodEnd", serviceEnd);
      }
      return invoice;
    }

    Object repository(String name, Object invoice) throws Exception {
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {type(name)},
          (proxy, method, arguments) -> {
            if (method.getName().equals("save")) {
              saved = arguments[0];
              return saved;
            }
            if (method.getReturnType() == long.class) {
              return 0L;
            }
            if (method.getReturnType() == Optional.class) {
              return Optional.empty();
            }
            if (method.getReturnType() == List.class) {
              return List.of(invoice);
            }
            throw new IllegalStateException(method.toString());
          });
    }

    Map<String, Object> closing(Object invoice, String reason, Instant at) throws Exception {
      Class<?> invoices = type("repository.BillingInvoiceRepository");
      Class<?> refunds = type("repository.RefundRequestRepository");
      Object service =
          type("service.RemainingPeriodRefunds")
              .getConstructor(invoices, refunds)
              .newInstance(
                  repository("repository.BillingInvoiceRepository", invoice),
                  repository("repository.RefundRequestRepository", invoice));
      Object subscription = blank("entity.Subscription");
      set(subscription, "id", SUBSCRIPTION);
      saved = null;
      service
          .getClass()
          .getMethod(
              "request", type("entity.Subscription"), Instant.class, type("entity.RefundReasonCode"))
          .invoke(service, subscription, at, constant("entity.RefundReasonCode", reason));
      Map<String, Object> values = new TreeMap<>();
      if (saved != null) {
        for (Field field : saved.getClass().getDeclaredFields()) {
          if (!Modifier.isStatic(field.getModifiers())) {
            field.setAccessible(true);
            values.put(field.getName(), String.valueOf(field.get(saved)));
          }
        }
      }
      return values;
    }

    long review(Object invoice, String reason, Instant at) throws Exception {
      Class<?> code = type("entity.RefundReasonCode");
      Object refund =
          type("entity.RefundRequest")
              .getMethod("receive", Long.class, Long.class, code, Long.class, Instant.class)
              .invoke(null, OFFICE, INVOICE, constant("entity.RefundReasonCode", reason), null, at);
      Method entitlement =
          type("service.RefundProcessingService")
              .getDeclaredMethod(
                  "entitlement",
                  type("entity.RefundRequest"),
                  type("entity.BillingInvoice"),
                  Instant.class);
      entitlement.setAccessible(true);
      return (Long) entitlement.invoke(null, refund, invoice, at);
    }

    String seconds(Object invoice) throws Exception {
      StringBuilder text = new StringBuilder();
      for (String service :
          List.of("RefundProcessingService", "RefundRequestService", "LateApprovalRefunds")) {
        Method method =
            type("service." + service).getDeclaredMethod("periodSeconds", type("entity.BillingInvoice"));
        method.setAccessible(true);
        text.append(method.invoke(null, invoice)).append(' ');
      }
      return text.toString();
    }
  }

  static Instant month(Instant start) {
    return start.atZone(SEOUL).plusMonths(1).toInstant();
  }

  static String quote(Version version, Object invoice, Instant at) throws Exception {
    StringBuilder text = new StringBuilder(version.seconds(invoice));
    for (String reason : List.of("CANCELLATION", "AUTH_SUSPENSION")) {
      text.append(version.closing(invoice, reason, at)).append(' ');
    }
    Class<?> reasons = version.type("entity.RefundReasonCode");
    for (Object reason : reasons.getEnumConstants()) {
      text.append(reason).append('=').append(version.review(invoice, reason.toString(), at)).append(' ');
    }
    return text.toString();
  }

  public static void main(String[] arguments) throws Exception {
    Version released = new Version(arguments[0]);
    int failed = 0;
    for (int index = 1; index < arguments.length; index++) {
      Version next = new Version(arguments[index]);
      long compared = 0;
      long different = 0;
      long noticed = 0;
      for (String issued :
          List.of(
              "2026-12-10T10:00:00.123456+09:00",
              "2026-12-31T23:59:30+09:00",
              "2027-01-28T23:59:30+09:00",
              "2027-01-31T09:30:00+09:00")) {
        Instant start = java.time.OffsetDateTime.parse(issued).toInstant();
        Instant end = month(start);
        Instant paidAt = start.plusSeconds(40);
        Object before = released.invoice(start, end, paidAt, null);
        Object after = next.invoice(start, end, paidAt, null);
        Object filled = next.invoice(start, end, paidAt, month(paidAt));
        for (Instant at = start;
            at.isBefore(end.plus(Duration.ofDays(95)));
            at = at.plus(Duration.ofMinutes(173)).plusSeconds(11)) {
          String expected = quote(released, before, at);
          String actual = quote(next, after, at);
          compared++;
          if (!expected.equals(actual)) {
            if (different++ == 0) {
              System.out.println("DIFFERENT at " + at + "\n  " + expected + "\n  " + actual);
            }
          }
          if (!expected.equals(quote(next, filled, at))) {
            noticed++;
          }
        }
        Instant middle = start.plus(Duration.ofDays(10));
        System.out.println(
            "QUOTE after ten days " + released.review(before, "CANCELLATION", middle)
                + " and " + next.review(after, "CANCELLATION", middle));
      }
      boolean passed = compared > 1000 && different == 0 && noticed > 0;
      System.out.println(
          (passed ? "CHECK_PASS" : "CHECK_FAIL") + " refund quotes of " + arguments[index]
              + ": compared " + compared + ", different " + different
              + ", noticed when the period is filled " + noticed);
      failed += passed ? 0 : 1;
    }
    System.exit(failed == 0 ? 0 : 1);
  }
}
