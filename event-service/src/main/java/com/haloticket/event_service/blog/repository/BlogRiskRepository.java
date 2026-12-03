package com.haloticket.event_service.blog.repository;

import com.haloticket.event_service.blog.entity.BlogRevisionRisk;
import com.haloticket.event_service.blog.model.BlogModel.RiskLevel;
import com.haloticket.event_service.blog.model.BlogModel.RiskStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

public interface BlogRiskRepository extends JpaRepository<BlogRevisionRisk, String> {
    interface Candidate {
        String getRevisionId();
        String getPostId();
    }

    interface Summary extends Candidate {
        RiskStatus getStatus();
        RiskLevel getRiskLevel();
        Integer getRiskScore();
        Boolean getComplete();
        Instant getAssessedAt();
        String getRulesetVersion();
    }

    @Query("""
            select r.revisionId as revisionId, r.postId as postId from BlogRevisionRisk r
            join BlogPost p on p.id = r.postId
            where r.status in ('QUEUED', 'RUNNING') and r.dueAt <= :now and p.deletedAt is null
            order by r.dueAt asc, r.revisionId asc
            """)
    List<Candidate> findDue(@Param("now") Instant now, Pageable limit);

    @Query("""
            select r.revisionId as revisionId, r.status as status, r.riskLevel as riskLevel,
                   r.riskScore as riskScore, r.complete as complete, r.assessedAt as assessedAt,
                   r.rulesetVersion as rulesetVersion
            from BlogRevisionRisk r where r.revisionId in :ids
            """)
    List<Summary> findSummaries(@Param("ids") Collection<String> revisionIds);

}
