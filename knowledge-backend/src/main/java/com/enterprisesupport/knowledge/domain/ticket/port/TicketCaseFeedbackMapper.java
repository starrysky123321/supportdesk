package com.enterprisesupport.knowledge.domain.ticket.port;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketCaseFeedbackEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface TicketCaseFeedbackMapper extends BaseMapper<TicketCaseFeedbackEntity> {
}
