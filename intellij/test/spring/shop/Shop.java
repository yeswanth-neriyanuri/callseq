package shop;

import org.springframework.beans.factory.annotation.*;
import org.springframework.context.*;
import org.springframework.context.annotation.*;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.data.repository.CrudRepository;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.*;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

/** A small application that uses what the diagrams know of Spring. */
@Controller @RequestMapping("/orders")
class OrderController {
  private final Orders orders;
  OrderController(Orders orders) { this.orders = orders; }
  @PostMapping("/{id}") void place() { orders.place(); }
}

interface Orders { void place(); }

@Service
class DefaultOrders implements Orders {
  @Autowired Payments payments;
  @Autowired @Qualifier("cash") Payments other;
  @jakarta.annotation.Resource Payments cardPayments;
  @Autowired Tax tax;
  final OrderRepository repository;
  final Audit audit;
  final Mail mail;
  final ApplicationEventPublisher events;

  DefaultOrders(OrderRepository repository, Audit audit, Mail mail, ApplicationEventPublisher events) {
    this.repository = repository;
    this.audit = audit;
    this.mail = mail;
    this.events = events;
  }

  @Transactional @Override public void place() {
    payments.pay();
    other.pay();
    cardPayments.pay();
    tax.of();
    repository.save("order");
    repository.findByName("order");
    audit();
    joined();
    audit.record();
    audit.outside();
    mail.send();
    mail.sendAll();
    events.publishEvent(new OrderPlaced());
    events.publishEvent(new OldEvent(this));
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW) public void audit() { new Gateway().send(); }
  @Transactional public void joined() { new Gateway().send(); }
}

/** Has a real save in the library's part, and a method of the project's own. */
interface OrderRepository extends CrudRepository<String, Long> { String findByName(String name); }

interface Payments {
  /** Takes the {@code money} &lt;now&gt;. Not later. */
  void pay();
}
@Component @Primary class CardPayments implements Payments {
  @Override public void pay() { new Gateway().send(); }
}
class CashPayments implements Payments {
  @Override public void pay() { new Till().open(); }
}
/** Not a bean, so never injected. */
class BrokenPayments implements Payments {
  @Override public void pay() { new Gateway().send(); }
}
@Configuration class Config {
  @Bean Payments cash() { return new CashPayments(); }
}

/** Which one there is depends on the profile, so neither is picked. */
interface Tax { void of(); }
@Component @Profile("eu") class EuropeanTax implements Tax {
  @Override public void of() { new Gateway().send(); }
}
@Component @Profile("us") class AmericanTax implements Tax {
  @Override public void of() { new Till().open(); }
}

@Service class Audit {
  @Transactional(propagation = Propagation.REQUIRES_NEW) public void record() { new Gateway().send(); }
  @Transactional(propagation = Propagation.NOT_SUPPORTED) public void outside() { new Gateway().send(); }
}

@Service class Mail {
  @Async public void send() { new Gateway().send(); }
  public void sendAll() { send(); }
}

class OrderPlaced {}
class OtherEvent {}
class OldEvent extends ApplicationEvent { OldEvent(Object source) { super(source); } }

@Component class Listeners {
  @EventListener void onOrder(OrderPlaced event) { new Gateway().send(); }
  @EventListener void onOther(OtherEvent event) { new Gateway().send(); }
  @EventListener @Order(1) void first(OrderPlaced event) { new Gateway().send(); }
  @TransactionalEventListener void onCommit(OrderPlaced event) { new Gateway().send(); }
  @Async @EventListener(OrderPlaced.class) public void later() { new Gateway().send(); }
}
@Component class OldListener implements ApplicationListener<OldEvent> {
  @Override public void onApplicationEvent(OldEvent event) { new Gateway().send(); }
}

@Component class Reports {
  @Autowired TransactionTemplate template;
  @Scheduled(cron = "0 0 * * * *") void nightly() {
    template.executeWithoutResult(status -> new Gateway().send());
    new Mail().send();
  }
}

class Gateway { void send() { System.out.println(); System.out.println(); } }
class Till { void open() { System.out.println(); System.out.println(); } }
