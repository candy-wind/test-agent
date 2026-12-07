package vip.mate.agent.platform.knowledge.dto;

import java.time.Instant;

/**
 * 知识库视图。vectorReady 只表示「当前是否具备向量检索条件」（EMBEDDING 路由可用），
 * 不是配置开关：没有路由时自动用关键词检索。
 */
public record KbView(
        Long id,
        String name,
        String description,
        Integer chunkSize,
        Integer chunkOverlap,
        long documentCount,
        long chunkCount,
        boolean vectorReady,
        String embeddingRoute,
        Instant createdAt
) {
}
