# GitHub GraphQL and CLI Snippets for `check-pr`

## Fetch unresolved review threads

```sh
gh api graphql -F owner='{owner}' -F repo='{repo}' -F pr='<PR_NUMBER>' -f query='
query($owner: String!, $repo: String!, $pr: Int!) {
  repository(owner: $owner, name: $repo) {
    pullRequest(number: $pr) {
      reviewThreads(last: 50) {
        nodes {
          id
          isResolved
          path
          line
          comments(first: 10) {
            nodes {
              id
              author { login }
              body
            }
          }
        }
      }
    }
  }
}'
```

## Reply to a review thread

```sh
gh api graphql -F threadId='<THREAD_ID>' -F body='<ASSESSMENT_AND_FIX_SUMMARY>' -f query='
mutation($threadId: ID!, $body: String!) {
  addPullRequestReviewThreadReply(input: {
    pullRequestReviewThreadId: $threadId,
    body: $body
  }) {
    comment { id }
  }
}'
```

## Resolve a review thread

```sh
gh api graphql -F threadId='<THREAD_ID>' -f query='
mutation($threadId: ID!) {
  resolveReviewThread(input: { threadId: $threadId }) {
    thread { isResolved }
  }
}'
```

## Comment, re-request review, and inspect checks

```sh
gh pr comment <PR_NUMBER> --body "Addressed review feedback in <SHA>: ..."
gh pr edit <PR_NUMBER> --add-reviewer "@copilot"
gh pr view <PR_NUMBER> --json statusCheckRollup
```
