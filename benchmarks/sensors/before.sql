INSERT IGNORE INTO sensor_reading (
                plant_id,
                robot_id,
                device_message_id,
                sensor_type,
                measured_value,
                unit,
                quality,
                measured_at,
                received_at
            ) VALUES (
                :plantId,
                :robotId,
                :deviceMessageId,
                :sensorType,
                :measuredValue,
                :unit,
                :quality,
                :measuredAt,
                :receivedAt
            )
