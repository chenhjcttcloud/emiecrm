package com.emie.crm.service;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.AuthService;
import com.emie.crm.security.PasswordCodec;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Role mutations are confined to the explicitly named disposable MySQL fixture. */
@EnabledIfEnvironmentVariable(named = "CRM_SYSTEM_ROLES_DB_TEST", matches = "1")
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(45)
class SystemRoleDatabaseTest {
  private static final String DATABASE = "emiecrm_system_roles_test";
  private static final String URL = "jdbc:mysql://emiecrm-role-permissions-fixture:3306/" + DATABASE
      + "?allowPublicKeyRetrieval=true&useSSL=false&characterEncoding=UTF-8&connectTimeout=5000&socketTimeout=15000";
  private JdbcTemplate jdbc;
  private CrmRepository db;
  private SystemService system;
  private AuthService auth;

  @BeforeEach void fixture() {
    var source = new DriverManagerDataSource(URL, "root", "fixture-only");
    jdbc = new JdbcTemplate(source);
    assertEquals(DATABASE, jdbc.queryForObject("SELECT DATABASE()", String.class));
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
    jdbc.update("DELETE FROM roles");
    db = new CrmRepository(jdbc, new ObjectMapper());
    var passwords = mock(PasswordCodec.class);
    system = new SystemService(db, passwords);
    auth = new AuthService(db, passwords, "1", "0");
  }

  @Test void newSalesRoleCanRegisterReceiptsWithoutApprovalOrSystemPrivileges() {
    system.run(null);

    assertEquals(Set.of("business.read", "business.write", "payment.write"), auth.permissions("销售"));
    assertFalse(auth.permissions("销售").contains("order.approve"));
    assertFalse(auth.permissions("销售").contains("system.manage"));
    assertEquals(3, permissionCount("销售"));
  }

  @Test void existingSalesRoleKeepsConfiguredPermissionsAcrossRestarts() {
    insertRole("销售", "保留管理员设置的说明", List.of("business.read", "business.write", "dashboard.read"));

    assertFalse(auth.permissions("销售").contains("payment.write"));
    system.run(null);
    var expected = Set.of("business.read", "business.write", "dashboard.read");
    assertEquals(expected, auth.permissions("销售"));
    assertEquals(3, permissionCount("销售"));
    assertEquals("保留管理员设置的说明", jdbc.queryForObject(
        "SELECT description FROM roles WHERE name='销售'", String.class));
    assertFalse(jdbc.queryForObject("SELECT builtin FROM roles WHERE name='销售'", Boolean.class));

    system.run(null);
    system.run(null);

    assertEquals(expected, auth.permissions("销售"));
    assertEquals(3, permissionCount("销售"), "Repeated startup must not append duplicate grants");
    assertEquals("保留管理员设置的说明", jdbc.queryForObject(
        "SELECT description FROM roles WHERE name='销售'", String.class));
    assertFalse(jdbc.queryForObject("SELECT builtin FROM roles WHERE name='销售'", Boolean.class));
  }

  @Test void financeDefaultAndUpgradeGrantReadOnlyReports() {
    system.run(null);
    assertEquals(Set.of("order.read","order.items.read","payment.read"), auth.permissions("财务"));
    jdbc.update("UPDATE roles SET description='维护业务数据，登记收款与核销',permissions=JSON_ARRAY('business.write','payment.write','business.read') WHERE name='财务'");
    system.run(null);
    assertEquals(Set.of("order.read","order.items.read","payment.read"), auth.permissions("财务"));
    jdbc.update("UPDATE roles SET description='按授权范围查看和导出订单',permissions=JSON_ARRAY('order.read') WHERE name='财务'");
    system.run(null);
    assertEquals(Set.of("order.read","order.items.read","payment.read"), auth.permissions("财务"));
    jdbc.update("UPDATE roles SET permissions=JSON_ARRAY('order.read') WHERE name='财务'");
    system.run(null);
    assertEquals(Set.of("order.read"), auth.permissions("财务"));
    jdbc.update("UPDATE roles SET permissions=JSON_ARRAY('order.read','dashboard.read') WHERE name='财务'");
    system.run(null);
    assertEquals(Set.of("order.read","dashboard.read"), auth.permissions("财务"));
  }

  @Test void customSalesRolesAndPendingUsersRetainTheirConfiguredPermissions() {
    insertRole("自定义销售", "自定义业务维护权限", List.of("business.read", "business.write"));
    insertRole("销售主管", "仅查看业务", List.of("business.read"));
    insertRole("待授权", "等待管理员授权", List.of());

    system.run(null);
    system.run(null);

    assertEquals(Set.of("business.read", "business.write"), auth.permissions("自定义销售"));
    assertEquals(Set.of("business.read"), auth.permissions("销售主管"));
    assertEquals(Set.of(), auth.permissions("待授权"));
    assertEquals(2, permissionCount("自定义销售"));
    assertEquals(1, permissionCount("销售主管"));
    assertEquals(0, permissionCount("待授权"));
    assertEquals("等待管理员授权", jdbc.queryForObject(
        "SELECT description FROM roles WHERE name='待授权'", String.class));
  }

  private void insertRole(String name, String description, List<String> permissions) {
    jdbc.update("INSERT INTO roles(name,description,permissions,builtin) VALUES(?,?,?,FALSE)",
        name, description, db.encode(permissions));
  }

  private int permissionCount(String role) {
    return jdbc.queryForObject("SELECT JSON_LENGTH(permissions) FROM roles WHERE name=?", Integer.class, role);
  }
}
