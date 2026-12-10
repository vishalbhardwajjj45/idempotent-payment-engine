package com.vishalkumar.paymentengine.service;

import com.vishalkumar.paymentengine.domain.OutboxEventEntity;

public interface OutboxEventBus {

    void publish(OutboxEventEntity event);
}
