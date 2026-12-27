package dev.jvmender.server;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ProjectMapper {
    @Select("SELECT count(*) FROM codeupgrade.project")
    long countProjects();

    @Insert("""
        INSERT INTO codeupgrade.project (name, repository_url, default_branch)
        VALUES (#{name}, #{url}, #{branch})
        ON CONFLICT (repository_url, default_branch) DO NOTHING
        """)
    int register(@Param("name") String name, @Param("url") String url, @Param("branch") String branch);
}
