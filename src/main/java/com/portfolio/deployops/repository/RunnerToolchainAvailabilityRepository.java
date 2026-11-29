package com.portfolio.deployops.repository;

import com.portfolio.deployops.domain.RunnerToolchainAvailability;
import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface RunnerToolchainAvailabilityRepository {
    @Insert("""
        INSERT INTO runner_toolchain_availability
          (project_id,spec_hash,runner_id,server_id,agent_binding_id,manager_system_id,daemon_id,image_reference,config_digest,
           platform,runner_config_hash,checked_at)
        VALUES (#{projectId},#{specHash},#{runnerId},#{serverId},#{agentBindingId},#{managerSystemId},#{daemonId},#{reference},#{configDigest},
                #{platform},#{runnerConfigHash},#{checkedAt})
        ON DUPLICATE KEY UPDATE server_id=VALUES(server_id),agent_binding_id=VALUES(agent_binding_id),
          manager_system_id=VALUES(manager_system_id),daemon_id=VALUES(daemon_id),image_reference=VALUES(image_reference),config_digest=VALUES(config_digest),
          platform=VALUES(platform),runner_config_hash=VALUES(runner_config_hash),checked_at=VALUES(checked_at)
        """)
    void save(RunnerToolchainAvailability value);

    @Select("""
        SELECT project_id,spec_hash,runner_id,server_id,agent_binding_id,manager_system_id,daemon_id,image_reference AS reference,
          config_digest,platform,runner_config_hash,checked_at FROM runner_toolchain_availability
        WHERE project_id=#{projectId} AND spec_hash=#{specHash} ORDER BY runner_id
        """)
    List<RunnerToolchainAvailability> observations(@Param("projectId") Long projectId, @Param("specHash") String specHash);
}
