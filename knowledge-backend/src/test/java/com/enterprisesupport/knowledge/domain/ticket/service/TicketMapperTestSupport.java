package com.enterprisesupport.knowledge.domain.ticket.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.enterprisesupport.knowledge.domain.ticket.model.SupportTicketEntity;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;

abstract class TicketMapperTestSupport {
    @BeforeAll
    static void initializeTicketMetadata() {
        // Mocked mappers bypass the Spring bootstrap that resolves lambda column names.
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "ticket-unit-test");
        assistant.setCurrentNamespace(SupportTicketEntity.class.getName());
        TableInfoHelper.initTableInfo(assistant, SupportTicketEntity.class);
    }
}
