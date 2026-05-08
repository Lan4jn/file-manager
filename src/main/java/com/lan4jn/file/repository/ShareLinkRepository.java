package com.lan4jn.file.repository;

import com.lan4jn.file.model.ShareLink;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ShareLinkRepository extends JpaRepository<ShareLink, Long> {
    Optional<ShareLink> findByShareCode(String shareCode);
    List<ShareLink> findByCreateByOrderByCreateTimeDesc(String createBy);
    @Query("select s from ShareLink s where s.createBy = ?1 and (s.hiddenByCreator is null or s.hiddenByCreator = false) order by s.createTime desc")
    List<ShareLink> findVisibleByCreateByOrderByCreateTimeDesc(String createBy);
    void deleteByShareCode(String shareCode);
}
