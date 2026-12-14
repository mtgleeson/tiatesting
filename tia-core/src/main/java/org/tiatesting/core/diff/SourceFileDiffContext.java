package org.tiatesting.core.diff;

import java.util.Objects;

public class SourceFileDiffContext {

    /**
     * The old file path including the filename of the source file impacted by a commit in the range analyzed.
     */
    String oldFilePath;

    /**
     * The new file path including the filename of the source file impacted by a commit in the range analyzed.
     * This will only be different to the oldFilePath if the file was renamed.
     */
    String newFilePath;

    /**
     * The VCS change type operation on the impacted source code file.
     */
    ChangeType changeType;

    /**
     * The file content for a source file impacted by a commit in the range analyzed.
     * The file content is based on the 'from' version of the commit range.
     */
    String sourceContentOriginal;

    /**
     * The file content for a source file impacted by a commit in the range analyzed.
     * The file content is based on the 'to' version of the commit range.
     */
    String sourceContentNew;

    /**
     * The VCS-native handle a {@code VCSReader} uses to fetch this file's content (P4: the depot
     * path; Git: the repo-relative path). Set when the diff context is built, before content is
     * loaded, so content can be fetched in a later, separate step for a chosen subset of files.
     * Null until set; excluded from {@link #equals}/{@link #hashCode} as it is populated
     * post-construction.
     */
    String vcsFetchKey;

    /**
     * The VCS-native handle to fetch this file's "before" content from, when it lives somewhere
     * else than the "after" content - a library publish diffed against a build released from
     * another depot path. Null when both sides share {@link #vcsFetchKey}. Excluded from
     * {@link #equals}/{@link #hashCode} as it is populated post-construction.
     */
    String originalVcsFetchKey;

    /**
     * The commit to fetch this file's "after" content at, when it is not the end of the range the
     * caller loads content for. Set by a library publish diffed against another depot location
     * whose tree held no file at the workspace head, so the comparison ran at the tree's first
     * change after it. Null to use the caller's range end. Excluded from
     * {@link #equals}/{@link #hashCode} as it is populated post-construction.
     */
    String vcsFetchCommit;

    /**
     * The commit to fetch this file's "before" content at, when it is not the base commit the
     * caller loads content from - see {@link #vcsFetchCommit}. Null to use the caller's base
     * commit. Excluded from {@link #equals}/{@link #hashCode} as it is populated post-construction.
     */
    String originalVcsFetchCommit;

    /**
     * The local filesystem path to read this file's "new" content from in local-changes mode.
     * Only populated by the Perforce reader (whose depot-path fetch key can't be turned back
     * into a workspace path without a {@code p4 where} round-trip); the Git reader derives the
     * local path from {@link #vcsFetchKey} and so leaves this null. Excluded from
     * {@link #equals}/{@link #hashCode} as it is populated post-construction.
     */
    String localContentPath;

    public SourceFileDiffContext(String oldFilePath, String newFilePath, ChangeType changeType) {
        this.oldFilePath = oldFilePath;
        this.newFilePath = newFilePath;
        this.changeType = changeType;
    }

    public String getOldFilePath() {
        return oldFilePath;
    }

    public String getNewFilePath() {
        return newFilePath;
    }

    public ChangeType getChangeType() {
        return changeType;
    }

    public void setChangeType(ChangeType changeType) {
        this.changeType = changeType;
    }

    public String getSourceContentOriginal() {
        return sourceContentOriginal;
    }

    public void setSourceContentOriginal(String sourceContentOriginal) {
        this.sourceContentOriginal = sourceContentOriginal;
    }

    public String getSourceContentNew() {
        return sourceContentNew;
    }

    public void setSourceContentNew(String sourceContentNew) {
        this.sourceContentNew = sourceContentNew;
    }

    public String getVcsFetchKey() {
        return vcsFetchKey;
    }

    public void setVcsFetchKey(String vcsFetchKey) {
        this.vcsFetchKey = vcsFetchKey;
    }

    /**
     * Name the handle to fetch this file's "before" content from. A diff between two source
     * locations reads its original side from the base location; any other diff reads both sides
     * through the same handle.
     *
     * @return the original-side fetch key when one was set, otherwise {@link #getVcsFetchKey()}
     */
    public String getOriginalVcsFetchKey() {
        return originalVcsFetchKey != null ? originalVcsFetchKey : vcsFetchKey;
    }

    /**
     * Set the handle to fetch this file's "before" content from, for a diff whose original side
     * lives at another source location than its new side.
     *
     * @param originalVcsFetchKey the original-side fetch key, or null to use {@link #getVcsFetchKey()}
     */
    public void setOriginalVcsFetchKey(String originalVcsFetchKey) {
        this.originalVcsFetchKey = originalVcsFetchKey;
    }

    /**
     * Name the commit this file's "after" content is fetched at.
     *
     * @return the pinned commit, or null to use the end of the caller's range
     */
    public String getVcsFetchCommit() {
        return vcsFetchCommit;
    }

    /**
     * Pin the commit this file's "after" content is fetched at, for a diff that compared a tree
     * at another commit than the caller's range end.
     *
     * @param vcsFetchCommit the commit, or null to use the end of the caller's range
     */
    public void setVcsFetchCommit(String vcsFetchCommit) {
        this.vcsFetchCommit = vcsFetchCommit;
    }

    /**
     * Name the commit this file's "before" content is fetched at.
     *
     * @return the pinned commit, or null to use the caller's base commit
     */
    public String getOriginalVcsFetchCommit() {
        return originalVcsFetchCommit;
    }

    /**
     * Pin the commit this file's "before" content is fetched at, for a diff that compared a tree
     * at another commit than the caller's base commit.
     *
     * @param originalVcsFetchCommit the commit, or null to use the caller's base commit
     */
    public void setOriginalVcsFetchCommit(String originalVcsFetchCommit) {
        this.originalVcsFetchCommit = originalVcsFetchCommit;
    }

    public String getLocalContentPath() {
        return localContentPath;
    }

    public void setLocalContentPath(String localContentPath) {
        this.localContentPath = localContentPath;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        SourceFileDiffContext that = (SourceFileDiffContext) o;
        return oldFilePath.equals(that.oldFilePath)
                && newFilePath.equals(that.newFilePath)
                && changeType == that.changeType
                && Objects.equals(sourceContentOriginal, that.sourceContentOriginal)
                && Objects.equals(sourceContentNew, that.sourceContentNew);
    }

    @Override
    public int hashCode() {
        return Objects.hash(oldFilePath, newFilePath, changeType, sourceContentOriginal, sourceContentNew);
    }

    @Override
    public String toString() {
        return "SourceFileDiffContext{" +
                "oldFilePath='" + oldFilePath + '\'' +
                ", newFilePath='" + newFilePath + '\'' +
                ", changeType=" + changeType +
                '}';
    }
    
}
