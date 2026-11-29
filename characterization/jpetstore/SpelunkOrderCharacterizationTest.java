/*
 * Spelunk characterization harness for the public JPetStore sample (tag jpetstore-6.4.0).
 *
 * This file is copied into a temporary checkout of the pinned upstream sources and executed with the upstream
 * Maven wrapper. It loads the original Spring XML contexts (WEB-INF/applicationContext.xml as root and
 * WEB-INF/spring-mvc.xml as the dispatcher child, mirroring web.xml), drives the production controllers through
 * Spring MVC MockMvc and observes the embedded HSQLDB seeded by the original schema/dataload scripts.
 * Nothing in the domain, service or mapper layer is mocked; observed values are recorded as-is.
 *
 * Java 8 compatible source on purpose (upstream compiles with release 8).
 */
package org.mybatis.jpetstore.web.controllers;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mybatis.jpetstore.domain.Cart;
import org.mybatis.jpetstore.domain.Order;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.ContextHierarchy;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.ModelAndView;

@ExtendWith(SpringExtension.class)
@WebAppConfiguration("src/main/webapp")
@ContextHierarchy({
    @ContextConfiguration(name = "root", locations = "file:src/main/webapp/WEB-INF/applicationContext.xml"),
    @ContextConfiguration(name = "dispatcher", locations = "file:src/main/webapp/WEB-INF/spring-mvc.xml") })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SpelunkOrderCharacterizationTest {

  static final String SUITE = "jpetstore-6.4.0:SpelunkOrderCharacterizationTest";
  static final String SOURCE_DIGEST = "4d9735754817d888d089d008c096d7fec983ee930734b8b5f3c44fec901eaed0";
  static final String OUTPUT_PROPERTY = "spelunk.observations";
  static final int EXPECTED_CASES = 4;

  /** Seeded data from database/jpetstore-hsqldb-dataload.sql. */
  static final String USERNAME = "j2ee";
  static final String PASSWORD = "j2ee";
  static final String ITEM_ID = "EST-1";

  /** Recorded in test order; written once in {@link #writeObservations()}. */
  private static final Map<String, Map<String, Object>> CASES = new LinkedHashMap<String, Map<String, Object>>();

  @Autowired
  private WebApplicationContext wac;

  @Autowired
  private DataSource dataSource;

  private MockMvc mockMvc;
  private JdbcTemplate jdbc;

  @BeforeEach
  void setUp() {
    mockMvc = MockMvcBuilders.webAppContextSetup(wac).build();
    jdbc = new JdbcTemplate(dataSource);
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Cases
  // ---------------------------------------------------------------------------------------------------------------

  /** POST /order/new confirmed=true with an empty session: no order in session. */
  @Test
  @org.junit.jupiter.api.Order(1)
  void confirmWithoutSession() throws Exception {
    MockHttpSession session = new MockHttpSession();
    Map<String, Object> before = snapshot();

    MvcResult result = mockMvc.perform(post("/order/new").session(session).param("confirmed", "true")).andReturn();

    Map<String, Object> after = snapshot();
    Map<String, Object> observed = new LinkedHashMap<String, Object>();
    observed.put("status", result.getResponse().getStatus());
    observed.put("view", viewName(result));
    observed.put("forwardedUrl", result.getResponse().getForwardedUrl());
    observed.put("message", modelValue(result, "message"));
    observed.put("modelHasOrder", modelValue(result, "order") != null);
    observed.put("sessionOrderPresent", session.getAttribute("order") != null);
    observed.put("ordersDelta", delta(before, after, "orders"));
    observed.put("sequenceDelta", delta(before, after, "ordernumNextId"));
    observed.put("inventoryDelta", delta(before, after, "inventoryQty"));
    record("confirm-without-session", observed);
  }

  /** Full real checkout: sign on, add seeded item to cart twice, open order form, submit billing, confirm. */
  @Test
  @org.junit.jupiter.api.Order(2)
  void confirmWithSessionOrder() throws Exception {
    MockHttpSession session = new MockHttpSession();
    Map<String, Object> setup = prepareSignedOnCartAndOrder(session, 2);

    MvcResult billing = mockMvc.perform(billingForm(post("/order/new").session(session))).andReturn();
    setup.put("billingView", viewName(billing));

    Order sessionOrderBefore = (Order) session.getAttribute("order");
    Object cartBefore = session.getAttribute("cart");
    Map<String, Object> before = snapshot();

    MvcResult result = mockMvc.perform(post("/order/new").session(session).param("confirmed", "true")).andReturn();

    Map<String, Object> after = snapshot();
    Object cartAfter = session.getAttribute("cart");
    Object modelOrder = modelValue(result, "order");

    Map<String, Object> observed = new LinkedHashMap<String, Object>();
    observed.put("setup", setup);
    observed.put("status", result.getResponse().getStatus());
    observed.put("view", viewName(result));
    observed.put("forwardedUrl", result.getResponse().getForwardedUrl());
    observed.put("message", modelValue(result, "message"));
    observed.put("modelSameOrder", modelOrder != null && modelOrder == sessionOrderBefore);
    observed.put("sessionOrderRetained", session.getAttribute("order") == sessionOrderBefore);
    observed.put("assignedOrderId", sessionOrderBefore == null ? null : sessionOrderBefore.getOrderId());
    observed.put("sequenceBefore", before.get("ordernumNextId"));
    observed.put("sequenceAfter", after.get("ordernumNextId"));
    observed.put("sequenceDelta", delta(before, after, "ordernumNextId"));
    observed.put("orderCountDelta", delta(before, after, "orders"));
    observed.put("orderStatusDelta", delta(before, after, "orderStatus"));
    observed.put("lineItemDelta", delta(before, after, "lineItems"));
    observed.put("inventoryBefore", before.get("inventoryQty"));
    observed.put("inventoryAfter", after.get("inventoryQty"));
    observed.put("inventoryDelta", delta(before, after, "inventoryQty"));
    observed.put("cartReplaced", cartAfter != null && cartAfter != cartBefore);
    observed.put("cartSizeBefore", cartBefore instanceof Cart ? ((Cart) cartBefore).getNumberOfItems() : null);
    observed.put("cartSizeAfter", cartAfter instanceof Cart ? ((Cart) cartAfter).getNumberOfItems() : null);
    if (sessionOrderBefore != null) {
      int orderId = sessionOrderBefore.getOrderId();
      observed.put("persistedUsername",
          singleOrNull("SELECT userid FROM orders WHERE orderid = ?", String.class, orderId));
      observed.put("persistedStatus",
          singleOrNull("SELECT status FROM orderstatus WHERE orderid = ?", String.class, orderId));
      observed.put("persistedLineItemQuantity", singleOrNull(
          "SELECT quantity FROM lineitem WHERE orderid = ? AND itemid = ?", Integer.class, orderId, ITEM_ID));
      observed.put("persistedCardType",
          singleOrNull("SELECT cardtype FROM orders WHERE orderid = ?", String.class, orderId));
    }
    record("confirm-with-session-order", observed);
  }

  /** shippingAddressRequired=true with a session order: merges submitted fields and routes to the shipping form. */
  @Test
  @org.junit.jupiter.api.Order(3)
  void shippingAddressRequired() throws Exception {
    MockHttpSession session = new MockHttpSession();
    Map<String, Object> setup = prepareSignedOnCartAndOrder(session, 1);
    Order initialOrder = (Order) session.getAttribute("order");
    Map<String, Object> before = snapshot();

    MvcResult result = mockMvc
        .perform(billingForm(post("/order/new").session(session)).param("shippingAddressRequired", "true"))
        .andReturn();

    Map<String, Object> after = snapshot();
    Object sessionOrder = session.getAttribute("order");
    Object modelOrder = modelValue(result, "order");

    Map<String, Object> observed = new LinkedHashMap<String, Object>();
    observed.put("setup", setup);
    observed.put("status", result.getResponse().getStatus());
    observed.put("view", viewName(result));
    observed.put("forwardedUrl", result.getResponse().getForwardedUrl());
    observed.put("savedToSession", sessionOrder != null);
    observed.put("modelSameOrder", modelOrder != null && modelOrder == sessionOrder);
    observed.put("sessionOrderSameInstance", sessionOrder == initialOrder);
    observed.put("sessionCardType", sessionOrder instanceof Order ? ((Order) sessionOrder).getCardType() : null);
    observed.put("sessionBillToFirstName",
        sessionOrder instanceof Order ? ((Order) sessionOrder).getBillToFirstName() : null);
    observed.put("ordersDelta", delta(before, after, "orders"));
    observed.put("sequenceDelta", delta(before, after, "ordernumNextId"));
    observed.put("inventoryDelta", delta(before, after, "inventoryQty"));
    record("shipping-address-required", observed);
  }

  /** No flags and no session order: request-bound order is saved to session and the confirm view is shown. */
  @Test
  @org.junit.jupiter.api.Order(4)
  void defaultsWithoutSessionOrder() throws Exception {
    MockHttpSession session = new MockHttpSession();
    Map<String, Object> before = snapshot();

    MvcResult result = mockMvc.perform(billingForm(post("/order/new").session(session))).andReturn();

    Map<String, Object> after = snapshot();
    Object sessionOrder = session.getAttribute("order");
    Object modelOrder = modelValue(result, "order");

    Map<String, Object> observed = new LinkedHashMap<String, Object>();
    observed.put("status", result.getResponse().getStatus());
    observed.put("view", viewName(result));
    observed.put("forwardedUrl", result.getResponse().getForwardedUrl());
    observed.put("savedToSession", sessionOrder != null);
    observed.put("modelSameOrder", modelOrder != null && modelOrder == sessionOrder);
    observed.put("sessionBillToFirstName",
        sessionOrder instanceof Order ? ((Order) sessionOrder).getBillToFirstName() : null);
    observed.put("sessionUsername", sessionOrder instanceof Order ? ((Order) sessionOrder).getUsername() : null);
    observed.put("sessionLineItemCount", sessionOrder instanceof Order && ((Order) sessionOrder).getLineItems() != null
        ? ((Order) sessionOrder).getLineItems().size() : null);
    observed.put("ordersDelta", delta(before, after, "orders"));
    observed.put("sequenceDelta", delta(before, after, "ordernumNextId"));
    record("defaults-without-session-order", observed);
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Real flow helpers (production controllers only)
  // ---------------------------------------------------------------------------------------------------------------

  private Map<String, Object> prepareSignedOnCartAndOrder(MockHttpSession session, int addCount) throws Exception {
    Map<String, Object> setup = new LinkedHashMap<String, Object>();
    MvcResult signon = mockMvc
        .perform(post("/account/signon").session(session).param("username", USERNAME).param("password", PASSWORD))
        .andReturn();
    setup.put("signonView", viewName(signon));
    Object accountBean = session.getAttribute("accountBean");
    setup.put("authenticated", accountBean instanceof AccountController.AccountSession
        && ((AccountController.AccountSession) accountBean).isAuthenticated());

    String addView = null;
    for (int i = 0; i < addCount; i++) {
      addView = viewName(
          mockMvc.perform(get("/cart/addItem").session(session).param("workingItemId", ITEM_ID)).andReturn());
    }
    setup.put("addItemView", addView);
    Object cart = session.getAttribute("cart");
    setup.put("cartSize", cart instanceof Cart ? ((Cart) cart).getNumberOfItems() : null);

    MvcResult form = mockMvc.perform(get("/order/new").session(session)).andReturn();
    setup.put("newOrderFormView", viewName(form));
    Object order = session.getAttribute("order");
    setup.put("sessionOrderCreated", order != null);
    setup.put("sessionOrderLineItems",
        order instanceof Order && ((Order) order).getLineItems() != null ? ((Order) order).getLineItems().size() : null);
    return setup;
  }

  private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder billingForm(
      org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder builder) {
    return builder.param("cardType", "Visa").param("creditCard", "999 9999 9999 9999").param("expiryDate", "12/03")
        .param("billToFirstName", "ABC").param("billToLastName", "XYX").param("billAddress1", "901 San Antonio Road")
        .param("billAddress2", "MS UCUP02-206").param("billCity", "Palo Alto").param("billState", "CA")
        .param("billZip", "94303").param("billCountry", "USA");
  }

  private Map<String, Object> snapshot() {
    Map<String, Object> s = new LinkedHashMap<String, Object>();
    s.put("orders", jdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class));
    s.put("orderStatus", jdbc.queryForObject("SELECT COUNT(*) FROM orderstatus", Integer.class));
    s.put("lineItems", jdbc.queryForObject("SELECT COUNT(*) FROM lineitem", Integer.class));
    s.put("inventoryQty", jdbc.queryForObject("SELECT qty FROM inventory WHERE itemid = ?", Integer.class, ITEM_ID));
    s.put("ordernumNextId",
        jdbc.queryForObject("SELECT nextid FROM sequence WHERE name = ?", Integer.class, "ordernum"));
    return s;
  }

  private <T> T singleOrNull(String sql, Class<T> type, Object... args) {
    List<T> rows = jdbc.queryForList(sql, type, args);
    return rows.isEmpty() ? null : rows.get(0);
  }

  private static Integer delta(Map<String, Object> before, Map<String, Object> after, String key) {
    Object b = before.get(key);
    Object a = after.get(key);
    if (!(b instanceof Number) || !(a instanceof Number)) {
      return null;
    }
    return ((Number) a).intValue() - ((Number) b).intValue();
  }

  private static String viewName(MvcResult result) {
    ModelAndView mav = result.getModelAndView();
    assertNotNull(mav, "controller returned no ModelAndView");
    return mav.getViewName();
  }

  private static Object modelValue(MvcResult result, String key) {
    ModelAndView mav = result.getModelAndView();
    return mav == null ? null : mav.getModel().get(key);
  }

  private static void record(String id, Map<String, Object> observed) {
    synchronized (CASES) {
      CASES.put(id, observed);
    }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Report
  // ---------------------------------------------------------------------------------------------------------------

  @AfterAll
  static void writeObservations() throws IOException {
    String target = System.getProperty(OUTPUT_PROPERTY);
    if (target == null || target.trim().isEmpty()) {
      return;
    }
    if (CASES.size() != EXPECTED_CASES) {
      // A case failed before recording; do not emit a partial report.
      return;
    }
    Map<String, Object> report = new LinkedHashMap<String, Object>();
    report.put("suite", SUITE);
    report.put("sourceDigest", SOURCE_DIGEST);
    List<Object> cases = new ArrayList<Object>();
    for (Map.Entry<String, Map<String, Object>> entry : CASES.entrySet()) {
      Map<String, Object> c = new LinkedHashMap<String, Object>();
      c.put("id", entry.getKey());
      c.put("observed", entry.getValue());
      cases.add(c);
    }
    report.put("cases", cases);

    Path out = Paths.get(target).toAbsolutePath();
    if (out.getParent() != null) {
      Files.createDirectories(out.getParent());
    }
    Path tmp = out.resolveSibling(out.getFileName() + ".tmp");
    Writer w = new OutputStreamWriter(Files.newOutputStream(tmp), StandardCharsets.UTF_8);
    try {
      StringBuilder sb = new StringBuilder();
      json(sb, report, 0);
      sb.append('\n');
      w.write(sb.toString());
    } finally {
      w.close();
    }
    Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  private static void json(StringBuilder sb, Object v, int indent) {
    if (v == null) {
      sb.append("null");
    } else if (v instanceof Boolean || v instanceof Number) {
      sb.append(v);
    } else if (v instanceof Map) {
      Iterator<? extends Map.Entry<?, ?>> it = ((Map<?, ?>) v).entrySet().iterator();
      if (!it.hasNext()) {
        sb.append("{}");
        return;
      }
      sb.append("{\n");
      while (it.hasNext()) {
        Map.Entry<?, ?> e = it.next();
        pad(sb, indent + 1);
        string(sb, String.valueOf(e.getKey()));
        sb.append(": ");
        json(sb, e.getValue(), indent + 1);
        sb.append(it.hasNext() ? ",\n" : "\n");
      }
      pad(sb, indent);
      sb.append('}');
    } else if (v instanceof Collection) {
      Iterator<?> it = ((Collection<?>) v).iterator();
      if (!it.hasNext()) {
        sb.append("[]");
        return;
      }
      sb.append("[\n");
      while (it.hasNext()) {
        pad(sb, indent + 1);
        json(sb, it.next(), indent + 1);
        sb.append(it.hasNext() ? ",\n" : "\n");
      }
      pad(sb, indent);
      sb.append(']');
    } else {
      string(sb, String.valueOf(v));
    }
  }

  private static void pad(StringBuilder sb, int indent) {
    for (int i = 0; i < indent; i++) {
      sb.append("  ");
    }
  }

  private static void string(StringBuilder sb, String s) {
    sb.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"':
          sb.append("\\\"");
          break;
        case '\\':
          sb.append("\\\\");
          break;
        case '\n':
          sb.append("\\n");
          break;
        case '\r':
          sb.append("\\r");
          break;
        case '\t':
          sb.append("\\t");
          break;
        default:
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
      }
    }
    sb.append('"');
  }
}
