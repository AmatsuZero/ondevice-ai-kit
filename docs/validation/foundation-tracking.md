# Foundation follow-up tracking

F01–F12 use matching milestones and one parent tracking issue per milestone on
GitHub and GitLab. The issue remains open until the full exit criteria in
[foundation follow-ups](foundation-followups.md) pass. Passing a scoped
sub-item does not close its parent issue. Detailed evidence and validation
criteria remain in this repository.

| ID | GitHub milestone | GitHub issue | GitLab milestone | GitLab issue |
| --- | --- | --- | --- | --- |
| F01 | [F01 iOS Picker and EXIF](https://github.com/AmatsuZero/ondevice-ai-kit/milestone/1) | [#1](https://github.com/AmatsuZero/ondevice-ai-kit/issues/1) | [F01 iOS Picker and EXIF](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/milestones/1) | [#1](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/issues/1) |
| F02 | [F02 Compose and Skia Resources](https://github.com/AmatsuZero/ondevice-ai-kit/milestone/2) | [#2](https://github.com/AmatsuZero/ondevice-ai-kit/issues/2) | [F02 Compose and Skia Resources](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/milestones/2) | [#2](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/issues/2) |
| F03 | [F03 Minimum OS Runtime](https://github.com/AmatsuZero/ondevice-ai-kit/milestone/3) | [#3](https://github.com/AmatsuZero/ondevice-ai-kit/issues/3) | [F03 Minimum OS Runtime](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/milestones/3) | [#3](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/issues/3) |
| F04 | [F04 iOS Speech and TTS](https://github.com/AmatsuZero/ondevice-ai-kit/milestone/4) | [#4](https://github.com/AmatsuZero/ondevice-ai-kit/issues/4) | [F04 iOS Speech and TTS](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/milestones/4) | [#4](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/issues/4) |
| F05 | [F05 Android Speech ASR](https://github.com/AmatsuZero/ondevice-ai-kit/milestone/5) | [#5](https://github.com/AmatsuZero/ondevice-ai-kit/issues/5) | [F05 Android Speech ASR](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/milestones/5) | [#5](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/issues/5) |
| F06 | [F06 Video SR and Export](https://github.com/AmatsuZero/ondevice-ai-kit/milestone/6) | [#6](https://github.com/AmatsuZero/ondevice-ai-kit/issues/6) | [F06 Video SR and Export](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/milestones/6) | [#6](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/issues/6) |
| F07 | [F07 Android LiteRT-LM](https://github.com/AmatsuZero/ondevice-ai-kit/milestone/7) | [#7](https://github.com/AmatsuZero/ondevice-ai-kit/issues/7) | [F07 Android LiteRT-LM](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/milestones/7) | [#7](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/issues/7) |
| F08 | [F08 Apple MLXVLM](https://github.com/AmatsuZero/ondevice-ai-kit/milestone/8) | [#8](https://github.com/AmatsuZero/ondevice-ai-kit/issues/8) | [F08 Apple MLXVLM](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/milestones/8) | [#8](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/issues/8) |
| F09 | [F09 Apple MLX Distribution](https://github.com/AmatsuZero/ondevice-ai-kit/milestone/9) | [#9](https://github.com/AmatsuZero/ondevice-ai-kit/issues/9) | [F09 Apple MLX Distribution](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/milestones/9) | [#9](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/issues/9) |
| F10 | [F10 Identity and PAD](https://github.com/AmatsuZero/ondevice-ai-kit/milestone/10) | [#10](https://github.com/AmatsuZero/ondevice-ai-kit/issues/10) | [F10 Identity and PAD](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/milestones/10) | [#10](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/issues/10) |
| F11 | [F11 P11 Quality and Resources](https://github.com/AmatsuZero/ondevice-ai-kit/milestone/11) | [#11](https://github.com/AmatsuZero/ondevice-ai-kit/issues/11) | [F11 P11 Quality and Resources](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/milestones/11) | [#11](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/issues/11) |
| F12 | [F12 Final Review and Freeze](https://github.com/AmatsuZero/ondevice-ai-kit/milestone/12) | [#12](https://github.com/AmatsuZero/ondevice-ai-kit/issues/12) | [F12 Final Review and Freeze](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/milestones/12) | [#12](<INTERNAL_GITLAB_BASE_URL>/home/common/ondevice-ai-kit/-/issues/12) |

## Updating progress

- Update the matching issue on both platforms when an F item changes state;
  avoid adding duplicate issues for individual sub-items.
- Keep the issue open while any full exit criterion remains unverified. Note
  newly completed sub-items without closing the parent issue.
- Update this repository's validation document with evidence before closing the
  remote issue. Close the issue only after the linked exit criteria pass; the
  platform will then show its milestone as complete.
- No due dates, assignees, or automatic cross-platform synchronization are set.
