package com.emie.crm.repository;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.mockito.Mockito.*;

class CrmRepositoryTest {
  @Test void stateSerializationLockDoesNotFetchOrParseTheBusinessSnapshot() {
    var jdbc = mock(JdbcTemplate.class);
    var mapper = mock(ObjectMapper.class);
    var db = new CrmRepository(jdbc, mapper);

    db.lockState();

    verify(jdbc).queryForList("SELECT id FROM state WHERE id=1 FOR UPDATE");
    verifyNoMoreInteractions(jdbc);
    verifyNoInteractions(mapper);
  }
}
