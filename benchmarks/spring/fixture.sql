-- Synthetic fixtures on an owned MySQL initialized with all archived migrations.
SET @u='90000000-0000-4000-8000-000000000001', @p='90000000-0000-4000-8000-000000000002',
    @r='90000000-0000-4000-8000-000000000003', @d='90000000-0000-4000-8000-000000000004';
INSERT INTO app_user(user_id,email,nickname) VALUES(@u,'qa@example.invalid','QA');
INSERT INTO plant(plant_id,user_id,species_id,life_stage_id,nickname)
SELECT @p,@u,species_id,life_stage_id,'QA plant' FROM species_growth_requirement ORDER BY requirement_id LIMIT 1;
INSERT INTO plant_growth_profile(plant_id,source_requirement_id,source_revision,soil_moisture_min_pct,
 soil_moisture_max_pct,temperature_min_c,temperature_max_c,humidity_min_pct,humidity_max_pct,
 illuminance_target_lux,photoperiod_hours,daily_light_target_lux_hour,recommended_watering_ml)
SELECT @p,requirement_id,revision,40,55,19,27,60,80,12000,15,180000,125
 FROM species_growth_requirement ORDER BY requirement_id LIMIT 1;
INSERT INTO robot(robot_id,user_id,device_uid,name) VALUES(@r,@u,'qa-robot','QA robot');
INSERT INTO iot_device(device_id,robot_id,device_uid,device_type) VALUES
 (@d,@r,'qa-pi','RASPBERRY_PI'),('90000000-0000-4000-8000-000000000005',@r,'qa-nav','JETSON_ORIN');
INSERT INTO plant_device_assignment(assignment_id,plant_id,robot_id)
 VALUES('90000000-0000-4000-8000-000000000006',@p,@r);
INSERT INTO robot_location(location_id,robot_id,location_type,pose_x,pose_y,pose_yaw)
 VALUES('90000000-0000-4000-8000-000000000007',@r,'HOME',1.25,2.5,0.125);

CREATE TABLE qa_outbox (
 request_id CHAR(36) NOT NULL PRIMARY KEY,
 payload JSON NOT NULL,
 state VARCHAR(16) NOT NULL,
 attempts INT NOT NULL DEFAULT 0,
 FOREIGN KEY (request_id) REFERENCES device_command(request_id),
 INDEX qa_outbox_ready(state,request_id)
) ENGINE=InnoDB;
